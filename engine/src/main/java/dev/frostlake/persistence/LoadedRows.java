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

package dev.frostlake.persistence;

import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowSource;
import dev.frostlake.storage.WrittenChunk;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32C;

/** The rows a checkpoint names, read from their files whole: each frame's checksum is judged before any row is used. */
final class LoadedRows implements RowSource {

    private final long checkpoint;
    private final Map<Long, LoadedFrame> frames;
    private long lastNumber = -1L;
    private LoadedFrame last;

    private LoadedRows(final long checkpoint, final Map<Long, LoadedFrame> frames) {
        this.checkpoint = checkpoint;
        this.frames = frames;
    }

    /**
     * Reads the frames.
     *
     * @param checkpoint the checkpoint's number
     * @param directory  where the files of rows lie
     * @param named      the frames the checkpoint names
     * @return the rows
     * @throws IOException when a file is missing or damaged
     */
    static LoadedRows read(final long checkpoint, final Path directory, final Map<Long, WrittenFrame> named)
            throws IOException {
        final Map<Long, List<WrittenFrame>> byFile = new TreeMap<Long, List<WrittenFrame>>();
        for (final WrittenFrame frame : named.values()) {
            List<WrittenFrame> held = byFile.get(Long.valueOf(frame.file));
            if (held == null) {
                held = new ArrayList<WrittenFrame>();
                byFile.put(Long.valueOf(frame.file), held);
            }
            held.add(frame);
        }
        final Map<Long, LoadedFrame> frames = new HashMap<Long, LoadedFrame>(named.size() * 2);
        for (final Map.Entry<Long, List<WrittenFrame>> file : byFile.entrySet()) {
            readFile(directory.resolve(CheckpointFiles.rowFile(file.getKey().longValue())), file.getValue(), frames);
        }
        return new LoadedRows(checkpoint, frames);
    }

    private static void readFile(final Path path, final List<WrittenFrame> named, final Map<Long, LoadedFrame> into)
            throws IOException {
        if (!Files.isRegularFile(path)) {
            throw new IOException("its file of rows " + path + " is missing");
        }
        try (RandomAccessFile in = new RandomAccessFile(path.toFile(), "r")) {
            final long length = in.length();
            if (length < 2 * Integer.BYTES || in.readInt() != RowFilesWriter.MAGIC) {
                throw new IOException("its file " + path + " holds no rows of a checkpoint");
            }
            final int format = in.readInt();
            if (format != RowFilesWriter.FORMAT) {
                throw new IOException("its file of rows " + path + " has format " + format
                    + ", which this version does not read");
            }
            for (final WrittenFrame frame : named) {
                final byte[] bytes;
                if (frame.offset + RowFilesWriter.FRAME_HEAD + frame.length <= length) {
                    in.seek(frame.offset + RowFilesWriter.FRAME_HEAD);
                    bytes = new byte[frame.length];
                    in.readFully(bytes);
                } else {
                    bytes = null;
                }
                final CRC32C sum = new CRC32C();
                if (bytes != null) {
                    sum.update(bytes, 0, bytes.length);
                }
                if (bytes == null || (int) sum.getValue() != frame.checksum) {
                    throw new IOException("its file of rows " + path + " is damaged at byte " + frame.offset);
                }
                final long[] ids = new long[frame.rows];
                try {
                    into.put(Long.valueOf(frame.number), new LoadedFrame(RowValues.read(bytes, frame.rows, ids), ids));
                } catch (final IOException unread) {
                    throw new IOException("its file of rows " + path + " cannot be read at byte " + frame.offset + ": "
                        + unread.getMessage(), unread);
                }
            }
        }
    }

    private LoadedFrame frame(final long place) {
        final long number = WrittenChunk.frameOf(place);
        if (number != lastNumber) {
            last = frames.get(Long.valueOf(number));
            lastNumber = number;
            if (last == null) {
                throw new IllegalStateException("the checkpoint names no frame " + number);
            }
        }
        return last;
    }

    @Override
    public Row row(final long place) {
        return frame(place).rows[WrittenChunk.positionOf(place)];
    }

    @Override
    public long id(final long place) {
        return frame(place).ids[WrittenChunk.positionOf(place)];
    }

    @Override
    public void keep(final long place, final Row stored) {
        frame(place).rows[WrittenChunk.positionOf(place)] = stored;
    }

    @Override
    public long checkpoint() {
        return checkpoint;
    }
}
