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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32C;
import java.util.zip.CheckedInputStream;
import java.util.zip.CheckedOutputStream;

/**
 * What a checkpoint's own file holds: everything but the rows, and the frames the rows lie in. The file ends with its
 * length and a checksum of all before them, and takes its name only once it is on the disk.
 */
final class CheckpointState {

    /** "FLCP": what the file begins with. */
    private static final int MAGIC = 0x464C4350;
    private static final int FORMAT = 1;
    private static final int END_BYTES = Long.BYTES + Integer.BYTES;

    CatalogSnapshot catalog;
    Map<String, TableDataSnapshot> tables;
    Map<String, TableDataSnapshot> shadowed;
    /** The frames that hold a row the checkpoint names, by number. */
    Map<Long, WrittenFrame> frames = new LinkedHashMap<Long, WrittenFrame>();
    /** The files those frames are in, by number, and how many bytes each has. */
    Map<Long, Long> files = new LinkedHashMap<Long, Long>();
    /** The number of the next frame. */
    long nextFrame;

    /**
     * Writes the file and forces it, and its name, onto the disk.
     *
     * @param checkpoint the checkpoint's directory
     * @throws IOException when it cannot be written
     */
    void write(final Path checkpoint) throws IOException {
        Files.createDirectories(checkpoint);
        final Path named = checkpoint.resolve(CheckpointFiles.STATE);
        final Path tmp = checkpoint.resolve(CheckpointFiles.STATE + ".tmp");
        try (FileOutputStream file = new FileOutputStream(tmp.toFile())) {
            final CheckedOutputStream sum = new CheckedOutputStream(new BufferedOutputStream(file, 1 << 16),
                new CRC32C());
            final DataOutputStream out = new DataOutputStream(sum);
            out.writeInt(MAGIC);
            out.writeInt(FORMAT);
            out.writeUTF(BuildInfo.version());
            out.writeLong(nextFrame);
            out.writeInt(files.size());
            for (final Map.Entry<Long, Long> each : files.entrySet()) {
                out.writeLong(each.getKey().longValue());
                out.writeLong(each.getValue().longValue());
            }
            out.writeInt(frames.size());
            for (final WrittenFrame frame : frames.values()) {
                out.writeLong(frame.number);
                out.writeLong(frame.file);
                out.writeLong(frame.offset);
                out.writeInt(frame.length);
                out.writeInt(frame.rows);
                out.writeInt(frame.checksum);
            }
            final ObjectOutputStream objects = new ObjectOutputStream(out);
            objects.writeObject(catalog);
            objects.writeObject(tables);
            objects.writeObject(shadowed);
            objects.flush();
            out.flush();
            final long length = file.getChannel().position() + END_BYTES;
            out.writeLong(length);
            out.writeInt((int) sum.getChecksum().getValue());
            out.flush();
            file.getFD().sync();
        }
        Files.move(tmp, named, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        DurableFiles.syncDirectory(checkpoint);
        DurableFiles.syncDirectory(checkpoint.toAbsolutePath().getParent());
    }

    /**
     * Reads a checkpoint's file, judging its checksum first.
     *
     * @param checkpoint the checkpoint's directory
     * @return what it holds
     * @throws IOException            when it is missing or damaged
     * @throws ClassNotFoundException when it holds what this version does not know
     */
    @SuppressWarnings("unchecked")
    static CheckpointState read(final Path checkpoint) throws IOException, ClassNotFoundException {
        final Path path = checkpoint.resolve(CheckpointFiles.STATE);
        if (!Files.isRegularFile(path)) {
            throw new IOException("its state file " + path + " is missing");
        }
        requireWhole(path);
        final CheckpointState state = new CheckpointState();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path), 1 << 16))) {
            in.readInt();
            final int format = in.readInt();
            final String writer = in.readUTF();
            if (format != FORMAT) {
                throw new IOException("its state file " + path + " has format " + format + ", written by Frostlake "
                    + writer + ", which this version does not read");
            }
            state.nextFrame = in.readLong();
            for (int left = in.readInt(); left > 0; left--) {
                state.files.put(Long.valueOf(in.readLong()), Long.valueOf(in.readLong()));
            }
            for (int left = in.readInt(); left > 0; left--) {
                final WrittenFrame frame = new WrittenFrame(in.readLong(), in.readLong(), in.readLong(), in.readInt(),
                    in.readInt(), in.readInt());
                state.frames.put(Long.valueOf(frame.number), frame);
            }
            final ObjectInputStream objects = new SavedObjectStream(in);
            state.catalog = (CatalogSnapshot) objects.readObject();
            state.tables = (HashMap<String, TableDataSnapshot>) objects.readObject();
            state.shadowed = (HashMap<String, TableDataSnapshot>) objects.readObject();
        }
        return state;
    }

    private static void requireWhole(final Path path) throws IOException {
        final long size = Files.size(path);
        try (CheckedInputStream sum = new CheckedInputStream(new BufferedInputStream(Files.newInputStream(path),
                1 << 16), new CRC32C())) {
            final DataInputStream in = new DataInputStream(sum);
            boolean whole = size > END_BYTES + Integer.BYTES && in.readInt() == MAGIC;
            if (whole) {
                in.skipNBytes(size - Integer.BYTES - END_BYTES);
                whole = in.readLong() == size;
                final int judged = (int) sum.getChecksum().getValue();
                whole &= in.readInt() == judged;
            }
            if (!whole) {
                throw new IOException("its state file " + path + " is damaged");
            }
        }
    }
}
