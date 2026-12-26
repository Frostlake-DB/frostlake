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

import dev.frostlake.BuildInfo;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowPlaces;
import dev.frostlake.storage.WrittenChunk;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32C;

/**
 * Writes the rows a checkpoint found new into its own files, in frames of up to 1,024 rows, each with a checksum. The
 * tables of a checkpoint share a file, and a large checkpoint takes several; no file is written to again.
 */
final class RowFilesWriter implements RowPlaces {

    /** "FLRW": what a file of rows begins with. */
    static final int MAGIC = 0x464C5257;
    static final int FORMAT = 1;
    /** The bytes before a frame's rows: its number, how many rows, how many bytes, and their checksum. */
    static final int FRAME_HEAD = Long.BYTES + 3 * Integer.BYTES;
    /** The bytes past which the next frame goes to another file. */
    private static final long FILE_BYTES = 256L << 20;
    /** The bytes past which a frame ends before it holds all the rows it may. */
    private static final int FRAME_BYTES = 8 << 20;

    private final Path directory;
    private final Set<Long> leaving;
    private final Map<Long, WrittenFrame> known;
    private final Map<Long, WrittenFrame> frames = new LinkedHashMap<Long, WrittenFrame>();
    private final List<Path> files = new ArrayList<Path>();
    private final RowValues values = new RowValues();
    /** How many bytes each file has, by its number. */
    private final Map<Long, Long> fileBytes = new LinkedHashMap<Long, Long>();
    private long nextFile;
    private long nextFrame;
    private long frame;
    private FileOutputStream file;
    private DataOutputStream out;
    private long offset;

    /**
     * @param directory where the files lie
     * @param nextFile  the number of the first file, which none has or had
     * @param nextFrame the number of the first frame, alike
     * @param known     the frames of the last successful checkpoint
     * @param leaving   the files whose rows are to be written again
     */
    RowFilesWriter(final Path directory, final long nextFile, final long nextFrame,
                   final Map<Long, WrittenFrame> known, final Set<Long> leaving) {
        this.directory = directory;
        this.nextFile = nextFile;
        this.nextFrame = nextFrame;
        this.frame = nextFrame;
        this.known = known;
        this.leaving = leaving;
    }

    @Override
    public long write(final Row row, final long id) throws IOException {
        if (values.count() == WrittenChunk.FRAME_ROWS || values.size() >= FRAME_BYTES) {
            endFrame();
        }
        if (values.count() == 0) {
            frame = nextFrame++;
        }
        final long place = frame * WrittenChunk.FRAME_ROWS + values.count();
        values.add(row, id);
        return place;
    }

    @Override
    public boolean stays(final long place) {
        final Long number = Long.valueOf(WrittenChunk.frameOf(place));
        final WrittenFrame held = known.get(number);
        return held == null || !leaving.contains(Long.valueOf(held.file));
    }

    /** Ends the frame begun, so that the next table begins one of its own. */
    void endFrame() throws IOException {
        final int rows = values.count();
        if (rows == 0) {
            return;
        }
        final byte[] bytes = values.finish();
        if (out != null && offset + bytes.length > FILE_BYTES) {
            endFile();
        }
        if (out == null) {
            beginFile();
        }
        final CRC32C sum = new CRC32C();
        sum.update(bytes, 0, bytes.length);
        final WrittenFrame ended = new WrittenFrame(frame, nextFile - 1, offset, bytes.length, rows,
            (int) sum.getValue());
        out.writeLong(frame);
        out.writeInt(rows);
        out.writeInt(bytes.length);
        out.writeInt(ended.checksum);
        out.write(bytes);
        offset += FRAME_HEAD + bytes.length;
        frames.put(Long.valueOf(frame), ended);
    }

    private void beginFile() throws IOException {
        Files.createDirectories(directory);
        final Path path = directory.resolve(CheckpointFiles.rowFile(nextFile));
        files.add(path);
        file = new FileOutputStream(path.toFile());
        nextFile++;
        out = new DataOutputStream(new BufferedOutputStream(file, 1 << 20));
        final byte[] head = head(nextFile - 1);
        out.write(head);
        offset = head.length;
    }

    /** What a file of rows begins with: what it is, its format, its writer and its number. */
    static byte[] head(final long number) throws IOException {
        final ByteArrayOutputStream head = new ByteArrayOutputStream();
        final DataOutputStream to = new DataOutputStream(head);
        final byte[] writer = BuildInfo.version().getBytes(StandardCharsets.UTF_8);
        to.writeInt(MAGIC);
        to.writeInt(FORMAT);
        to.writeShort(writer.length);
        to.write(writer);
        to.writeLong(number);
        return head.toByteArray();
    }

    private void endFile() throws IOException {
        out.flush();
        file.getFD().sync();
        out.close();
        fileBytes.put(Long.valueOf(nextFile - 1), Long.valueOf(offset));
        out = null;
        file = null;
    }

    /** Ends the last file and forces all of them, and their names, onto the disk. */
    void finish() throws IOException {
        endFrame();
        if (out != null) {
            endFile();
        }
        if (!files.isEmpty()) {
            DurableFiles.syncDirectory(directory);
            DurableFiles.syncDirectory(directory.toAbsolutePath().getParent());
        }
    }

    /** Lets go of a file still open: the checkpoint failed. */
    void close() {
        if (file != null) {
            try {
                file.close();
            } catch (final IOException unclosed) {
                // The file is deleted either way.
                file = null;
            }
            file = null;
            out = null;
        }
    }

    /** The files begun so far. */
    List<Path> files() {
        return files;
    }

    /** The frames written. */
    Map<Long, WrittenFrame> frames() {
        return frames;
    }

    /** The files written, by number, and how many bytes each has. */
    Map<Long, Long> fileBytes() {
        return fileBytes;
    }

    long nextFile() {
        return nextFile;
    }

    long nextFrame() {
        return nextFrame;
    }
}
