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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.UUID;

/**
 * One streaming channel of a pipe, and what the service keeps for it: the offset token of the last batch committed,
 * the counts of rows parsed, inserted and rejected, the last rejection, and the two sequencers a continuation token
 * carries - the client sequencer, which every open of the channel moves, and the row sequencer, which every batch
 * moves. A token is the channel's next only while both are the channel's own, so opening a channel again ends every
 * token issued before.
 *
 * <p>A channel is read and changed under its own monitor: its batches are appended one at a time, and an open waits
 * for the batch being appended.
 */
public final class StreamingChannel {

    /** The status of a channel that takes rows (documented: any other status asks for the channel to be reopened). */
    public static final String SUCCESS = "SUCCESS";

    private final String database;
    private final String schema;
    private final String pipe;
    private final String name;
    private final long createdOnMs;
    private volatile long clientSequencer;
    private volatile long rowSequencer;
    /** What tells this opening's tokens from those of a channel dropped and made again under the same name. */
    private String opening = "";
    private String statusCode = SUCCESS;
    private volatile String lastCommittedOffsetToken;
    private long rowsInserted;
    private long rowsParsed;
    private long rowsErrorCount;
    private String lastErrorOffsetUpperBound;
    private String lastErrorMessage;
    private long lastErrorTimestampMs;
    private long batches;
    private long processingMs;
    /** The request that sent the last batch committed, and the continuation token it carried; null before one. */
    private String lastRequestId;
    private String lastRequestToken;
    private boolean dropped;

    /**
     * @param database    the pipe's database
     * @param schema      the pipe's schema
     * @param pipe        the pipe
     * @param name        the channel's name
     * @param createdOnMs when the channel was first opened, in milliseconds
     */
    public StreamingChannel(final String database, final String schema, final String pipe, final String name,
                            final long createdOnMs) {
        this.database = database;
        this.schema = schema;
        this.pipe = pipe;
        this.name = name;
        this.createdOnMs = createdOnMs;
    }

    /**
     * What a channel is held under: its pipe's place and its own name, as the catalog spells them.
     *
     * @param database the pipe's database
     * @param schema   the pipe's schema
     * @param pipe     the pipe
     * @param name     the channel's name
     * @return the key
     */
    public static String key(final String database, final String schema, final String pipe, final String name) {
        return database + '\u0000' + schema + '\u0000' + pipe + '\u0000' + name;
    }

    /**
     * The channel as a listing tells it. A batch being appended holds the channel until it is committed, so the
     * listing reads the figures without waiting for it: those of the batch before, or some of this one's.
     */
    public IngestChannel listed() {
        return new IngestChannel(database, schema, pipe, name, createdOnMs, clientSequencer, rowSequencer,
            lastCommittedOffsetToken);
    }

    /** When the channel was first opened, in milliseconds. */
    public long createdOnMs() {
        return createdOnMs;
    }

    /** The key this channel is held under. */
    public String key() {
        return key(database, schema, pipe, name);
    }

    /** The pipe's database. */
    public String database() {
        return database;
    }

    /** The pipe's schema. */
    public String schema() {
        return schema;
    }

    /** The pipe the channel writes through. */
    public String pipe() {
        return pipe;
    }

    /** The channel's name. */
    public String name() {
        return name;
    }

    /** Whether the channel was dropped: one found dropped is no longer the registry's. */
    public boolean isDropped() {
        return dropped;
    }

    /** Marks the channel dropped. */
    public void markDropped() {
        dropped = true;
    }

    /** The offset token of the last batch committed, or null before the first. */
    public String lastCommittedOffsetToken() {
        return lastCommittedOffsetToken;
    }

    /**
     * Opens the channel, again where it was open: the client sequencer moves, which ends every continuation token
     * issued before, and the row sequencer starts over. The counts and the committed offset token stay.
     *
     * @param offsetToken the offset token the open sets, or null to keep the committed one
     * @return the continuation token of the first batch
     */
    public String open(final String offsetToken) {
        clientSequencer++;
        rowSequencer = 0;
        lastRequestId = null;
        lastRequestToken = null;
        opening = UUID.randomUUID().toString().substring(0, 8);
        statusCode = SUCCESS;
        if (offsetToken != null) {
            lastCommittedOffsetToken = offsetToken;
        }
        return continuationToken();
    }

    /** The continuation token the channel's next batch has to carry. */
    public String continuationToken() {
        return clientSequencer + "_" + rowSequencer + "_" + opening;
    }

    /**
     * Judges the continuation token a batch carries: it has to be the channel's next. The token of the batch
     * committed last is taken again from the request that sent that batch - a client that did not get its answer
     * sends the batch again under the same request id - and then nothing is loaded: the answer is the one it missed.
     *
     * @param token     the token a batch carries
     * @param requestId the id the request names itself by, or null
     * @return true where the batch is the one committed last, sent again
     * @throws StreamingRefusal where the token is neither
     */
    public boolean isRepeatOfLast(final String token, final String requestId) {
        if (requestId != null && requestId.equals(lastRequestId) && token != null
                && token.equals(lastRequestToken)) {
            return true;
        }
        final String[] parts = token == null ? new String[0] : token.split("_", -1);
        final long client;
        final long row;
        try {
            if (parts.length != 3) {
                throw new NumberFormatException(token);
            }
            client = Long.parseLong(parts[0]);
            row = Long.parseLong(parts[1]);
        } catch (final NumberFormatException unreadable) {
            throw StreamingRefusal.badRequest("The continuation token is not one this service issued.");
        }
        if (client != clientSequencer || !opening.equals(parts[2])) {
            throw new StreamingRefusal(409, StreamingRefusal.STALE_TOKEN, StreamingRefusal.STALE_TOKEN_MESSAGE);
        }
        if (row != rowSequencer) {
            throw new StreamingRefusal(409, StreamingRefusal.ROW_SEQUENCER,
                "Row sequencer in the continuation token is not the channel's next. Please reopen the channel");
        }
        return false;
    }

    /**
     * Records a committed batch: the counts, the batch's last rejection, the offset token it commits, and the row
     * sequencer moved on.
     *
     * @param loaded      what became of the batch's rows
     * @param offsetToken the offset token the batch commits, or null where it names none
     * @param elapsedMs   how long the batch took
     * @param requestId   the id the batch's request names itself by, or null
     */
    public void committed(final StreamingLoadResult loaded, final String offsetToken, final long elapsedMs,
                          final String requestId) {
        lastRequestToken = continuationToken();
        lastRequestId = requestId;
        rowSequencer++;
        rowsParsed += loaded.parsed();
        rowsInserted += loaded.inserted();
        rowsErrorCount += loaded.rejected();
        if (loaded.rejected() > 0) {
            lastErrorMessage = loaded.lastError();
            lastErrorTimestampMs = System.currentTimeMillis();
            lastErrorOffsetUpperBound = offsetToken;
        }
        if (offsetToken != null) {
            lastCommittedOffsetToken = offsetToken;
        }
        batches++;
        processingMs += elapsedMs;
    }

    /**
     * Marks the channel as one that has to be opened again, for the reason a status code names.
     *
     * @param code the status code
     */
    public void invalidate(final String code) {
        statusCode = code;
    }

    /**
     * The channel's status as the endpoints answer it.
     *
     * @return the status object
     */
    public ObjectNode status() {
        final ObjectNode status = JsonNodeFactory.instance.objectNode();
        status.put("database_name", database);
        status.put("schema_name", schema);
        status.put("pipe_name", pipe);
        status.put("channel_name", name);
        status.put("channel_status_code", statusCode);
        status.put("last_committed_offset_token", lastCommittedOffsetToken);
        status.put("created_on_ms", createdOnMs);
        status.put("rows_inserted", rowsInserted);
        status.put("rows_parsed", rowsParsed);
        status.put("rows_error_count", rowsErrorCount);
        status.put("last_error_offset_upper_bound", lastErrorOffsetUpperBound);
        status.put("last_error_message", lastErrorMessage);
        if (lastErrorTimestampMs > 0) {
            status.put("last_error_timestamp", Instant.ofEpochMilli(lastErrorTimestampMs).toString());
            status.put("last_error_timestamp_ms", lastErrorTimestampMs);
        } else {
            status.putNull("last_error_timestamp");
            status.putNull("last_error_timestamp_ms");
        }
        status.put("snowflake_avg_processing_latency_ms", batches == 0 ? 0L : processingMs / batches);
        return status;
    }

    /**
     * Everything kept for the channel, for the file a restart reads it from.
     *
     * @return the kept state
     */
    public ObjectNode kept() {
        final ObjectNode kept = status();
        kept.put("client_sequencer", clientSequencer);
        kept.put("row_sequencer", rowSequencer);
        kept.put("opening", opening);
        kept.put("batches", batches);
        kept.put("processing_ms", processingMs);
        kept.put("last_request_id", lastRequestId);
        kept.put("last_request_token", lastRequestToken);
        return kept;
    }

    /**
     * A channel as a file kept it.
     *
     * @param kept what {@link #kept} wrote
     * @return the channel
     */
    public static StreamingChannel restored(final JsonNode kept) {
        final StreamingChannel channel = new StreamingChannel(kept.path("database_name").asString(""),
            kept.path("schema_name").asString(""), kept.path("pipe_name").asString(""),
            kept.path("channel_name").asString(""), kept.path("created_on_ms").asLong(0L));
        channel.statusCode = kept.path("channel_status_code").asString(SUCCESS);
        channel.lastCommittedOffsetToken = text(kept, "last_committed_offset_token");
        channel.rowsInserted = kept.path("rows_inserted").asLong(0L);
        channel.rowsParsed = kept.path("rows_parsed").asLong(0L);
        channel.rowsErrorCount = kept.path("rows_error_count").asLong(0L);
        channel.lastErrorOffsetUpperBound = text(kept, "last_error_offset_upper_bound");
        channel.lastErrorMessage = text(kept, "last_error_message");
        channel.lastErrorTimestampMs = kept.path("last_error_timestamp_ms").asLong(0L);
        channel.clientSequencer = kept.path("client_sequencer").asLong(0L);
        channel.rowSequencer = kept.path("row_sequencer").asLong(0L);
        channel.opening = kept.path("opening").asString("");
        channel.batches = kept.path("batches").asLong(0L);
        channel.processingMs = kept.path("processing_ms").asLong(0L);
        channel.lastRequestId = text(kept, "last_request_id");
        channel.lastRequestToken = text(kept, "last_request_token");
        return channel;
    }

    private static String text(final JsonNode kept, final String field) {
        final JsonNode value = kept.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }
}
