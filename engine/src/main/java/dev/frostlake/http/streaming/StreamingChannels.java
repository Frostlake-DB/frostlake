/*
 * Copyright 2026 MLorek
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.frostlake.http.streaming;

import dev.frostlake.metastore.IngestChannel;
import dev.frostlake.metastore.IngestChannels;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The channels the server holds. Where the engine logs its commits ahead (see {@code durability.walEnabled}), a
 * channel is kept in a file beside the log, written as each open, batch and drop ends, so a server that starts
 * again on the directory finds every channel as it was: its committed offset token, its counts and its sequencers,
 * the continuation token of its next batch still the one it issued last. The file is written after the batch's
 * rows are committed, so a server stopped between the two has the rows and the offset token of the batch before:
 * the client that opens the channel again sends that batch again. Without the log the channels live as long as the
 * server does.
 */
public final class StreamingChannels implements IngestChannels {

    /** The file the channels are kept in, in the engine's data directory. */
    public static final String FILE_NAME = "streaming-channels.json";

    private static final Logger logger = LoggerFactory.getLogger(StreamingChannels.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, StreamingChannel> channels = new ConcurrentHashMap<>();
    /** What the file holds for each channel, as its owner last wrote it. */
    private final Map<String, ObjectNode> kept = new ConcurrentHashMap<>();
    private final Path file;

    /**
     * @param directory the directory the channels are kept in, or null to keep them in memory alone
     */
    public StreamingChannels(final Path directory) {
        this.file = directory == null ? null : directory.resolve(FILE_NAME);
        if (file != null && Files.isRegularFile(file)) {
            restore();
        }
    }

    private void restore() {
        try {
            final JsonNode all = MAPPER.readTree(Files.readAllBytes(file));
            for (final JsonNode one : all.path("channels")) {
                final StreamingChannel channel = StreamingChannel.restored(one);
                channels.put(channel.key(), channel);
                kept.put(channel.key(), channel.kept());
            }
        } catch (final IOException | JacksonException unreadable) {
            logger.warn("The streaming channels kept in {} cannot be read and start anew: {}", file,
                unreadable.getMessage());
        }
    }

    /**
     * The channel held under a key.
     *
     * @param key the channel's key
     * @return the channel, or null
     */
    public StreamingChannel find(final String key) {
        return channels.get(key);
    }

    @Override
    public List<IngestChannel> opened() {
        final List<IngestChannel> opened = new ArrayList<>();
        for (final StreamingChannel channel : channels.values()) {
            // The channel that is never opened is its pipe's, and is none a client made.
            if (!StreamingNames.ELASTIC.equals(channel.name())) {
                opened.add(channel.listed());
            }
        }
        return opened;
    }

    /**
     * The channel of a name, made where none is held.
     *
     * @param database the pipe's database
     * @param schema   the pipe's schema
     * @param pipe     the pipe
     * @param name     the channel's name
     * @return the channel
     */
    public StreamingChannel obtain(final String database, final String schema, final String pipe,
                                   final String name) {
        final String key = StreamingChannel.key(database, schema, pipe, name);
        StreamingChannel channel = channels.get(key);
        if (channel == null) {
            final StreamingChannel made = new StreamingChannel(database, schema, pipe, name,
                System.currentTimeMillis());
            final StreamingChannel raced = channels.putIfAbsent(key, made);
            channel = raced == null ? made : raced;
        }
        return channel;
    }

    /**
     * Records a channel as it stands. The caller holds the channel's monitor.
     *
     * @param channel the channel
     */
    public void changed(final StreamingChannel channel) {
        if (file == null) {
            return;
        }
        kept.put(channel.key(), channel.kept());
        write();
    }

    /**
     * Drops a channel. The caller holds the channel's monitor.
     *
     * @param channel the channel
     */
    public void drop(final StreamingChannel channel) {
        channel.markDropped();
        channels.remove(channel.key(), channel);
        if (file != null) {
            kept.remove(channel.key());
            write();
        }
    }

    /** Writes the file whole: beside it first and forced, then moved into its place. */
    private synchronized void write() {
        final ObjectNode all = JsonNodeFactory.instance.objectNode();
        final ArrayNode list = all.putArray("channels");
        for (final ObjectNode one : kept.values()) {
            list.add(one);
        }
        final Path beside = file.resolveSibling(FILE_NAME + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            try (FileChannel out = FileChannel.open(beside, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                final ByteBuffer bytes = ByteBuffer.wrap(all.toString().getBytes(StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) {
                    out.write(bytes);
                }
                out.force(true);
            }
            Files.move(beside, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException failed) {
            throw new UncheckedIOException("The streaming channels cannot be written to " + file, failed);
        }
    }
}
