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

import dev.frostlake.config.S3PathResolver;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.security.StoredSecretCipher;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.storage.WrittenRows;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The checkpoints of a write-ahead log, each of which writes the rows that are new since the last one and names the
 * files the others lie in. A checkpoint counts once the log's marker names it ({@link #committed}); until then the last
 * successful one is what the next is written over, and nothing it names is deleted.
 *
 * <p>Rows that no checkpoint names any more stay in their file. A file more than half of whose bytes are such rows is
 * written again without them by a later checkpoint, and so are the smallest files where there are many: the rows then
 * take at most about twice what those named do. A checkpoint does a bounded part of it, and
 * one after a failed one none.
 */
public final class CheckpointStore {

    /**
     * For the engine's own tests: whether every checkpoint is read back from the disk and compared with the engine's
     * rows before the log names it.
     */
    static final String READ_BACK = "frostlake.checkpoints.readBack";

    /** The files past which the smallest are written into one, and how many of them at once. */
    private static final int MOST_SMALL_FILES = 32;
    private static final int GATHERED_AT_ONCE = 24;
    /** The bytes from which on a file is left alone however many there are. */
    private static final long SMALL_FILE_BYTES = 64L << 20;
    /** The bytes of rows nothing names that no file is written again for. */
    private static final long LEAST_UNNAMED_BYTES = 64L << 10;
    /** The bytes one checkpoint may write again, or an eighth of all there are where that is more. */
    private static final long LEAST_AGAIN_BYTES = 64L << 20;
    private static final int SHARE_AGAIN = 8;

    private final Path directory;
    private final StoredSecretCipher cipher;
    private final S3PathResolver s3Resolver;
    /** The last successful checkpoint: its number, the frames it names, their live rows, and the files' sizes. */
    private long number = -1L;
    private Map<Long, WrittenFrame> frames = new HashMap<Long, WrittenFrame>();
    private Map<Long, Integer> liveRows = new HashMap<Long, Integer>();
    private Map<Long, Long> fileBytes = new HashMap<Long, Long>();
    /** The numbers of the next file and frame: neither is ever given twice, a failed checkpoint's included. */
    private long nextFile = -1L;
    private long nextFrame;
    private CheckpointDraft draft;
    /** Whether the last one failed: on a disk nearly full the next then writes no more than it has to. */
    private boolean failedBefore;

    CheckpointStore(final Path directory, final StoredSecretCipher cipher, final S3PathResolver s3Resolver) {
        this.directory = directory;
        this.cipher = cipher;
        this.s3Resolver = s3Resolver;
    }

    /**
     * Writes a checkpoint, on the disk when this returns: the log may name it.
     *
     * @param ref           the checkpoint's name
     * @param sequence      its number
     * @param catalog       the catalog
     * @param storageEngine the tables' rows
     * @throws IOException when it cannot be written; what it wrote is then deleted by {@link #abandon}
     */
    void write(final String ref, final long sequence, final Catalog catalog, final StorageEngine storageEngine)
            throws IOException {
        if (nextFile < 0) {
            nextFile = CheckpointFiles.highestRowFile(directory) + 1;
        }
        final RowFilesWriter files = new RowFilesWriter(directory.resolve(CheckpointFiles.ROWS), nextFile, nextFrame,
            frames, failedBefore ? Collections.<Long>emptySet() : filesToWriteAgain());
        final CheckpointDraft begun = new CheckpointDraft(sequence, files);
        draft = begun;
        try {
            final CheckpointTableData tables = new CheckpointTableData(storageEngine, sequence, number, files);
            final CheckpointState state = new CheckpointState();
            state.catalog = CatalogSnapshotWriter.buildSnapshot(catalog, storageEngine, tables);
            // A secret's value lies on disk under the engine's key, where it has one.
            SecretSnapshotProtection.protect(state.catalog, cipher);
            state.tables = tables.held().tables();
            state.shadowed = tables.held().shadowedTables();
            files.finish();
            begun.written = tables.written();
            begun.account(frames, fileBytes);
            state.frames = begun.frames;
            state.files = begun.fileBytes;
            state.nextFrame = files.nextFrame();
            state.write(directory.resolve(ref));
            if (Boolean.getBoolean(READ_BACK)) {
                CheckpointReadBack.compare(directory, ref, begun);
            }
        } finally {
            files.close();
            nextFile = files.nextFile();
            nextFrame = files.nextFrame();
        }
    }

    /** The log names the checkpoint written last: the next one is written over it. */
    public void committed() {
        number = draft.number;
        frames = draft.frames;
        liveRows = draft.liveRows;
        fileBytes = draft.fileBytes;
        for (final Map.Entry<TableStorage, WrittenRows> table : draft.written.entrySet()) {
            table.getKey().setWrittenRows(table.getValue());
        }
        failedBefore = false;
        draft = null;
    }

    /**
     * Lets go of a checkpoint that failed.
     *
     * @param mayBeNamed whether the log may name it all the same, so that its files stay
     */
    public void abandon(final boolean mayBeNamed) {
        if (draft != null && !mayBeNamed) {
            for (final Path file : draft.files.files()) {
                CheckpointFiles.deleteFile(file);
            }
        }
        failedBefore = true;
        draft = null;
    }

    /** Deletes the files of rows the last successful checkpoint does not name. */
    public void dropUnnamed() {
        CheckpointFiles.deleteRowFilesBut(directory, number < 0 ? Collections.<Long>emptySet() : fileBytes.keySet());
    }

    /**
     * Restores a checkpoint into an engine that holds nothing yet; nothing is changed where a file of it is missing or
     * damaged.
     *
     * @param ref           the checkpoint's name
     * @param sequence      its number
     * @param catalog       the catalog
     * @param storageEngine takes the rows
     * @throws IOException            when it cannot be read
     * @throws ClassNotFoundException when it holds what this version does not know
     */
    void restore(final String ref, final long sequence, final Catalog catalog, final StorageEngine storageEngine)
            throws IOException, ClassNotFoundException {
        final CheckpointState state = CheckpointState.read(directory.resolve(ref));
        final LoadedRows rows = LoadedRows.read(sequence, directory.resolve(CheckpointFiles.ROWS), state.frames);
        SecretSnapshotProtection.reveal(state.catalog, cipher);
        CatalogSnapshotReader.applySnapshot(state.catalog, CheckpointTableData.restored(state, rows), s3Resolver,
            catalog, storageEngine);
        number = sequence;
        frames = state.frames;
        fileBytes = state.files;
        nextFrame = state.nextFrame;
        final LiveRows live = new LiveRows();
        for (final TableDataSnapshot table : CheckpointTableData.all(state)) {
            for (final long[] runs : table.stored.chunks()) {
                live.add(runs);
            }
        }
        liveRows = live.counts();
    }

    /** The files whose rows the next checkpoint writes again. */
    private Set<Long> filesToWriteAgain() {
        final Map<Long, Long> live = new HashMap<Long, Long>();
        long all = 0L;
        for (final WrittenFrame frame : frames.values()) {
            final Integer rows = liveRows.get(Long.valueOf(frame.number));
            final long bytes = rows == null ? 0L
                : (long) (RowFilesWriter.FRAME_HEAD + frame.length) * rows.intValue() / frame.rows;
            final Long before = live.get(Long.valueOf(frame.file));
            live.put(Long.valueOf(frame.file), Long.valueOf(bytes + (before == null ? 0L : before.longValue())));
            all += bytes;
        }
        final List<Long> wasteful = new ArrayList<Long>();
        final List<Long> small = new ArrayList<Long>();
        for (final Map.Entry<Long, Long> file : live.entrySet()) {
            final long bytes = fileBytes.get(file.getKey()).longValue();
            final long unnamed = bytes - file.getValue().longValue();
            if (unnamed * 2 > bytes && unnamed > LEAST_UNNAMED_BYTES) {
                wasteful.add(file.getKey());
            } else if (bytes < SMALL_FILE_BYTES) {
                small.add(file.getKey());
            }
        }
        final Comparator<Long> leastFirst = new Comparator<Long>() {
            @Override
            public int compare(final Long one, final Long other) {
                return Long.compare(live.get(one).longValue(), live.get(other).longValue());
            }
        };
        wasteful.sort(leastFirst);
        if (small.size() > MOST_SMALL_FILES) {
            small.sort(leastFirst);
            wasteful.addAll(small.subList(0, GATHERED_AT_ONCE));
        }
        final Set<Long> chosen = new HashSet<Long>();
        long left = Math.max(LEAST_AGAIN_BYTES, all / SHARE_AGAIN);
        for (final Long file : wasteful) {
            left -= live.get(file).longValue();
            if (left < 0 && !chosen.isEmpty()) {
                break;
            }
            chosen.add(file);
        }
        return chosen;
    }
}
