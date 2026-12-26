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

package dev.frostlake.metastore.model;

import dev.frostlake.executor.StatementClock;
import dev.frostlake.metastore.Named;
import dev.frostlake.metastore.Taggable;
import dev.frostlake.storage.ChangeCounted;
import dev.frostlake.storage.ReadMark;
import dev.frostlake.storage.RowReads;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.storage.SnapshotSequence;
import dev.frostlake.storage.StatementReadSet;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Represents a Snowflake Stream - Change Data Capture (CDC) mechanism
 * Streams record DML changes (INSERT, UPDATE, DELETE) made to a table
 */
public class Stream implements Named, Taggable, ChangeCounted, RowsLocked {


    private final String name;
    private String sourceTableName;
    /**
     * The table a table stream reads, once bound: the table ITSELF, not whatever its name later names. A rename,
     * a move or a swap keeps the stream on it, and a table created afterwards under the old name is another
     * table. Snowflake documents both: "Renaming a source object does not break a stream", and when "a source
     * object is dropped and a new object is created with the same name", the stream "is not linked to the new
     * object". Null until bound; a stream restored from a snapshot or copied by a clone binds on first use, by
     * its recorded name read where the stream lives (see {@code StreamSources}).
     */
    private volatile Table sourceTable;
    /**
     * The lock on the stream's change records and its place in them, for the requests of an engine whose sessions
     * apply their changes beside each other: a statement that writes the stream's table, or consumes the stream,
     * takes it alone with the tables it changes, and a request that holds the engine's data still shares it from
     * its first read of the stream - before it takes the stream's monitor, which the statement that changes the
     * records takes holding the lock.
     */
    private final transient ReentrantReadWriteLock rowsLock = new ReentrantReadWriteLock();
    /** The view a view stream is bound to, null while it is not bound yet. */
    private volatile View sourceView;
    /**
     * The tables a VIEW stream's view reads, bound like {@link #sourceTable}, in the order of
     * {@link #getBaseTableNames}: null until bound.
     */
    private volatile List<Table> baseTables;
    private final StreamSourceType sourceType;
    private final StreamType streamType;
    private final boolean showInitialRows;
    /**
     * The change records from the first one no read has consumed yet, in capture order. Offsets and cuts count every
     * record ever captured; the consumed ones before the offset are read by nothing and are dropped as the offset
     * passes them (see {@link #discarded}).
     */
    private final List<StreamRecord> records;
    /**
     * How many changes were made to what a read lists: a record captured, a version noted, the offset moved. A
     * statement that reads the stream beside other sessions' statements tells by it whether the stream stands as it
     * read it, so each change and its count are one step under the stream's monitor, as each read is.
     */
    private volatile long changeCount;
    /**
     * How many of those changes reach what a read ending at a record lists: the offset moved, the initial rows set
     * or the records rewritten - every change but a record captured or a version noted (see {@link StreamCut}).
     */
    private long listedChanges;
    /** How many records were captured before the first one {@link #records} holds: consumed and dropped. */
    private long discarded;
    private LocalDateTime createdAt;
    /** When a consuming statement last moved the offset, or null before any did (see stale_after). */
    private LocalDateTime lastConsumedAt;
    private long currentOffset;
    private boolean stale;
    /** Whether the stream is a table stream cloned with its schema or database after its table went. */
    private boolean lostInClone;
    /** Whether the stream was re-bound to tables that replaced the ones it read (see {@link #restartOn}). */
    private boolean rebound;
    /** The tables a re-bind that kept the stream's changes lists it as reading (see {@link #showOn}), or null. */
    private List<Table> shownTables;
    private String comment;
    /**
     * The rows a SHOW_INITIAL_ROWS stream reports until it is first consumed — the source's rows at the
     * stream's starting point, as inserts — or null once consumed. While they are pending no change shows;
     * consuming them leaves the offset at the starting point, so the changes made since then show next.
     */
    private List<StreamRecord> initialRecords;
    /** The same moment in the order table snapshots are taken in, which tells apart moments one millisecond holds. */
    private long offsetSequence = SnapshotSequence.mark();
    /**
     * The versions of the tables the stream reads that commits wrote past its offset, in the order the commits wrote
     * them. That is the order of their places among the offsets where a commit numbers its versions; where DML
     * applies at once a version carries the place of its statement and is written by its transaction's COMMIT, so a
     * transaction that commits after a later one's writes an earlier place behind a later one. Every reader tells a
     * version by its place and none by where it stands in the list (see {@link #getPendingVersions}).
     */
    private final List<StreamVersion> versions = new ArrayList<>();
    /** A dynamic-table stream's image of the table's rows at the last refresh it saw. */
    private List<List<Object>> refreshImage;
    /** The identities of {@link #refreshImage}'s rows, in its order, or null when not known. */
    private List<String> refreshImageIds;
    /** The refresh {@link #refreshImage} holds the rows of, or null where that is not known. */
    private transient DynamicTableRefresh refreshImageOf;
    /** The number given last to a change of a source no DML writes (see {@link #getChangesNumbered}). */
    private long changesNumbered;

    public Stream(final String name, final String sourceTableName, final StreamType streamType) {
        this(name, sourceTableName, StreamSourceType.TABLE, streamType, false);
    }

    public Stream(final String name, final String sourceTableName, final StreamType streamType, final boolean showInitialRows) {
        this(name, sourceTableName, StreamSourceType.TABLE, streamType, showInitialRows);
    }

    public Stream(final String name, final String sourceTableName, final StreamSourceType sourceType, final StreamType streamType, final boolean showInitialRows) {
        this.name = name;
        this.sourceTableName = sourceTableName;
        this.sourceType = sourceType;
        this.streamType = streamType;
        this.showInitialRows = showInitialRows;
        this.records = new ArrayList<>();
        // The creating statement's instant, which a replayed statement reproduces (see SqlObject).
        this.createdAt = StatementClock.hostLocal();
        this.currentOffset = 0;
        this.stale = false;
    }

    /**
     * Whether a change record APPENDED a row: an INSERT that no UPDATE produced. The insert half of an
     * update pair carries the same change type and is deliberately not an append — live-verified, a row
     * that already existed contributes nothing to an append-only view however often it is rewritten.
     */
    public static boolean isAppend(final StreamRecord record) {
        return record.getChangeType() == ChangeType.INSERT && !record.isUpdate();
    }

    public synchronized void addRecord(final StreamRecord record) {
        // For append-only streams, only track actual INSERTs (not UPDATE-generated INSERTs)
        if (streamType != StreamType.STANDARD && !isAppend(record)) {
            return;
        }
        changeCount++;
        records.add(record);
    }

    /**
     * Removes a dropped column's slot from the change records the stream holds, so a record captured
     * before a DROP COLUMN reads through the table's current columns as the account's streams do. The
     * records keep their number and order.
     *
     * @param index       the dropped column's position before the drop
     * @param capturedFrom the table the records must have been captured from (upper-case bare name), or
     *                     null for every record — a table stream's records all come from its one table
     */
    public synchronized void dropColumnSlot(final int index, final String capturedFrom) {
        changeCount++;
        listedChanges++;
        for (int i = 0; i < records.size(); i++) {
            final StreamRecord record = records.get(i);
            if (capturedFrom == null || capturedFrom.equalsIgnoreCase(record.getSourceTable())) {
                records.set(i, record.withoutSlot(index));
            }
        }
    }

    /**
     * Appends a newly added column's value to the change records the stream holds, when a record is
     * exactly one slot short — every record captured before the ADD COLUMN.
     *
     * @param width        the table's column count after the add
     * @param value        the value the new column takes in rows that already exist
     * @param capturedFrom the table the records must have been captured from (upper-case bare name), or
     *                     null for every record
     */
    public synchronized void appendColumnSlot(final int width, final Object value, final String capturedFrom) {
        changeCount++;
        listedChanges++;
        for (int i = 0; i < records.size(); i++) {
            final StreamRecord record = records.get(i);
            if ((capturedFrom == null || capturedFrom.equalsIgnoreCase(record.getSourceTable()))
                    && record.getValues() != null && record.getValues().size() == width - 1) {
                records.set(i, record.withSlotAppended(value));
            }
        }
    }

    public List<StreamRecord> getUnconsumedRecords() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            return unconsumedRecordsUpTo(captured());
        }
    }

    /**
     * The unconsumed change records consolidated to the NET delta per logical row, which is what a
     * SELECT from a stream returns in Snowflake: a row inserted then updated inside the window is a
     * single INSERT of its final image (ISUPDATE false); inserted then deleted cancels out
     * entirely; a pre-existing row updated repeatedly nets to one DELETE(original)+INSERT(final)
     * pair (ISUPDATE true); updated then deleted nets to a plain DELETE of the original image.
     * A table's rows, a view's tables' among them, are chained by their row id, which every change of
     * a row carries. A stage's files and a dynamic table's rows known by no identity take an id per
     * change, so where no change has the id they are chained by value image (an update pair's DELETE
     * half matches the entry whose current image it removes). A row's INSERT after its DELETE under
     * one id is the row coming back, an update of it or no change at all. APPEND_ONLY streams record only true
     * INSERTs, so they are returned as-is.
     */
    public List<StreamRecord> getUnconsumedNetRecords() {
        RowReads.reading(this);
        final List<StreamRecord> raw;
        synchronized (this) {
            StatementReadSet.note(this);
            if (initialRecords != null) {
                return new ArrayList<>(initialRecords);
            }
            raw = unconsumedRecordsUpTo(captured());
        }
        // Netted outside the monitor: a statement capturing a change does not wait for it.
        return netRecordsOf(raw);
    }

    /**
     * The net unconsumed records as {@link #getUnconsumedNetRecords}, of the records before {@code cut} alone: what a
     * read inside a transaction lists, the changes captured before the transaction began (see
     * {@link #recordsBefore}). The transaction's own changes are not among them (live-verified).
     *
     * @param cut the records the read ends at
     * @return the net records
     */
    public List<StreamRecord> getUnconsumedNetRecordsUpTo(final long cut) {
        RowReads.reading(this);
        final List<StreamRecord> raw;
        synchronized (this) {
            noteReadUpTo(cut);
            if (initialRecords != null) {
                return new ArrayList<>(initialRecords);
            }
            raw = unconsumedRecordsUpTo(cut);
        }
        return netRecordsOf(raw);
    }

    /**
     * The unconsumed records that APPENDED a row, in the order the appends happened, with the values each
     * row was appended WITH — the append-only view of the change window.
     *
     * <p>This is not the net delta filtered to its inserts, and the difference is visible three ways,
     * all live-verified: a row inserted and then updated inside the window reports the value it was
     * inserted with rather than its current one; a row inserted and then deleted inside the window is
     * still reported, because a later delete does not un-append it; and a row that already existed
     * reports nothing however it is rewritten, because rewriting is not appending.
     *
     * <p>{@code cut} ends the window as it ends {@link #getUnconsumedNetRecordsUpTo}'s.
     */
    public List<StreamRecord> getUnconsumedAppendsUpTo(final long cut) {
        RowReads.reading(this);
        synchronized (this) {
            noteReadUpTo(cut);
            if (initialRecords != null) {
                return new ArrayList<>(initialRecords);
            }
            final List<StreamRecord> appends = new ArrayList<>();
            for (final StreamRecord record : unconsumedRecordsUpTo(cut)) {
                if (isAppend(record)) {
                    appends.add(record);
                }
            }
            return appends;
        }
    }

    private List<StreamRecord> unconsumedRecordsUpTo(final long cut) {
        final long end = Math.min(cut, captured());
        if (currentOffset >= end) {
            return new ArrayList<>();
        }
        return new ArrayList<>(records.subList(held(currentOffset), held(end)));
    }

    /** Where the record captured {@code position}-th (counting every record ever captured) is in {@link #records}. */
    private int held(final long position) {
        return (int) (position - discarded);
    }

    /** Drops the records before the offset: consumed, they are read by nothing (no read starts before the offset). */
    private void discardConsumed() {
        if (currentOffset > discarded) {
            records.subList(0, held(currentOffset)).clear();
            discarded = currentOffset;
        }
    }

    private List<StreamRecord> netRecordsOf(final List<StreamRecord> raw) {
        if (streamType != StreamType.STANDARD) {
            return raw;
        }

        final List<StreamNetChange> net = new ArrayList<>();
        // Hash-chained index of each OPEN entry's CURRENT image (scoped by source table): the
        // former linear findByCurrentImage scan cost O(k²·cells) per stream read. Buckets are kept
        // in NET (creation) order via the per-entry sequence, so the first-match rule for
        // identical duplicate rows is exactly the scan's.
        final Map<List<Object>, List<StreamNetChange>> byImage = new HashMap<>();
        final Map<StreamNetChange, Integer> creationSeq = new IdentityHashMap<>();
        // Each row there is a change of, by its id, and a deleted one, which an INSERT of the same id brings back.
        final Map<List<Object>, StreamNetChange> openById = new HashMap<>();
        final Map<List<Object>, StreamNetChange> deletedById = new HashMap<>();
        int nextSeq = 0;
        for (int i = 0; i < raw.size(); i++) {
            final StreamRecord record = raw.get(i);
            final boolean isUpdatePair = record.isUpdate()
                && record.getChangeType() == ChangeType.DELETE
                && i + 1 < raw.size()
                && raw.get(i + 1).isUpdate()
                && raw.get(i + 1).getChangeType() == ChangeType.INSERT
                && raw.get(i + 1).getRowId() == record.getRowId();

            if (isUpdatePair) {
                // UPDATE (old -> new): advance the matching entry's current image, else start a pair.
                final List<Object> oldImage = record.getValues();
                final List<Object> newImage = raw.get(i + 1).getValues();
                i++;
                final StreamNetChange existing = openOf(record, openById, byImage);
                if (existing != null) {
                    unindexImage(byImage, existing);
                    existing.setNewValues(newImage);
                    indexImage(byImage, creationSeq, existing);
                } else {
                    final StreamNetChange change =
                        new StreamNetChange(oldImage, newImage, record.getRowId(), record.getSourceTable());
                    creationSeq.put(change, Integer.valueOf(nextSeq++));
                    net.add(change);
                    openById.put(idKey(record), change);
                    indexImage(byImage, creationSeq, change);
                }
            } else if (record.getChangeType() == ChangeType.INSERT) {
                final StreamNetChange back = deletedById.remove(idKey(record));
                if (back != null) {
                    back.setNewValues(record.getValues());
                    openById.put(idKey(record), back);
                    indexImage(byImage, creationSeq, back);
                    continue;
                }
                final StreamNetChange change =
                    new StreamNetChange(null, record.getValues(), record.getRowId(), record.getSourceTable());
                creationSeq.put(change, Integer.valueOf(nextSeq++));
                net.add(change);
                openById.put(idKey(record), change);
                indexImage(byImage, creationSeq, change);
            } else {
                // Plain DELETE: cancel a row born in this window, close out an updated row, or
                // record the delete of a pre-existing row.
                final StreamNetChange existing = openOf(record, openById, byImage);
                openById.remove(idKey(record));
                if (existing == null) {
                    final StreamNetChange change =
                        new StreamNetChange(record.getValues(), null, record.getRowId(), record.getSourceTable());
                    creationSeq.put(change, Integer.valueOf(nextSeq++));
                    net.add(change);
                    deletedById.put(idKey(record), change);
                } else if (existing.getOldValues() == null) {
                    unindexImage(byImage, existing);
                    net.remove(existing);
                } else {
                    unindexImage(byImage, existing);
                    existing.setNewValues(null);
                    deletedById.put(idKey(record), existing);
                }
            }
        }

        final List<StreamRecord> out = new ArrayList<>();
        for (final StreamNetChange change : net) {
            if (change.getOldValues() == null && change.getNewValues() == null) {
                continue;
            }
            if (change.getOldValues() == null) {
                out.add(new StreamRecord(change.getNewValues(), ChangeType.INSERT, false, change.getRowId(), change.getSourceTable()));
            } else if (change.getNewValues() == null) {
                out.add(new StreamRecord(change.getOldValues(), ChangeType.DELETE, false, change.getRowId(), change.getSourceTable()));
            } else if (change.getOldValues().equals(change.getNewValues())) {
                // An update that leaves the row as it was is no change of it (live-verified).
                continue;
            } else {
                out.add(new StreamRecord(change.getOldValues(), ChangeType.DELETE, true, change.getRowId(), change.getSourceTable()));
                out.add(new StreamRecord(change.getNewValues(), ChangeType.INSERT, true, change.getRowId(), change.getSourceTable()));
            }
        }
        return out;
    }

    /** The open change of the row a DELETE or an update's DELETE half is of, or null when the window has none. */
    private StreamNetChange openOf(final StreamRecord record, final Map<List<Object>, StreamNetChange> openById,
                                   final Map<List<Object>, List<StreamNetChange>> byImage) {
        final StreamNetChange known = openById.get(idKey(record));
        final boolean everyChangeNamesItsRow = sourceType == StreamSourceType.TABLE
            || sourceType == StreamSourceType.VIEW;
        return known != null || everyChangeNamesItsRow ? known
            : firstByImage(byImage, record.getValues(), record.getSourceTable());
    }

    /** A record's row id with the table it is of, which another record of the row shares. */
    private static List<Object> idKey(final StreamRecord record) {
        final List<Object> key = new ArrayList<>(2);
        key.add(record.getSourceTable());
        key.add(Long.valueOf(record.getRowId()));
        return key;
    }

    private static List<Object> imageKey(final List<Object> image, final String sourceTable) {
        final List<Object> key = new ArrayList<>(2);
        key.add(sourceTable);
        key.add(image);
        return key;
    }

    /** Index an OPEN entry (a live current image) under its image key, keeping the bucket in net
     *  (creation) order so {@link #firstByImage} answers exactly what the linear scan did. */
    private static void indexImage(final Map<List<Object>, List<StreamNetChange>> byImage,
                                   final Map<StreamNetChange, Integer> creationSeq,
                                   final StreamNetChange change) {
        if (change.getNewValues() == null) {
            return;
        }
        final List<Object> key = imageKey(change.getNewValues(), change.getSourceTable());
        List<StreamNetChange> bucket = byImage.get(key);
        if (bucket == null) {
            bucket = new ArrayList<>();
            byImage.put(key, bucket);
        }
        final int seq = creationSeq.get(change).intValue();
        int pos = bucket.size();
        while (pos > 0 && creationSeq.get(bucket.get(pos - 1)).intValue() > seq) {
            pos--;
        }
        bucket.add(pos, change);
    }

    private static void unindexImage(final Map<List<Object>, List<StreamNetChange>> byImage,
                                     final StreamNetChange change) {
        if (change.getNewValues() == null) {
            return;
        }
        final List<Object> key = imageKey(change.getNewValues(), change.getSourceTable());
        final List<StreamNetChange> bucket = byImage.get(key);
        if (bucket != null) {
            for (int i = 0; i < bucket.size(); i++) {
                if (bucket.get(i) == change) {
                    bucket.remove(i);
                    break;
                }
            }
            if (bucket.isEmpty()) {
                byImage.remove(key);
            }
        }
    }

    private static StreamNetChange firstByImage(final Map<List<Object>, List<StreamNetChange>> byImage,
                                                final List<Object> image, final String sourceTable) {
        final List<StreamNetChange> bucket = byImage.get(imageKey(image, sourceTable));
        return bucket == null || bucket.isEmpty() ? null : bucket.get(0);
    }

    public synchronized void consume() {
        changeCount++;
        listedChanges++;
        lastConsumedAt = StatementClock.hostLocal();
        // Consuming the initial rows leaves the offset at the starting point.
        if (initialRecords != null) {
            initialRecords = null;
            return;
        }
        // Consuming a stream advances the offset
        currentOffset = captured();
        offsetSequence = SnapshotSequence.mark();
        dropConsumedVersions();
        discardConsumed();
    }

    /**
     * Notes a version a commit wrote of a table the stream reads. Each version of a table is a moment of its own: one
     * whose statement started in the millisecond of the version before it is a millisecond after that one, so that a
     * listing ordered by the time tells the versions in the order they were written.
     *
     * @param version the version
     */
    public synchronized void addVersion(final StreamVersion version) {
        changeCount++;
        for (int i = versions.size() - 1; i >= 0; i--) {
            if (versions.get(i).getBaseTable().equals(version.getBaseTable())) {
                versions.add(version.following(versions.get(i)));
                return;
            }
        }
        versions.add(version);
    }

    /**
     * A COMMIT begins to capture its changes in the stream.
     *
     * @return what takes them back where the COMMIT does not complete
     */
    public synchronized StreamCapture beginCapture() {
        return new StreamCapture(this, captured(), versions.size());
    }

    /** Drops the records and the versions captured past a place {@link #beginCapture} noted. */
    synchronized void dropCapturedPast(final long recordsBefore, final int versionsBefore) {
        changeCount++;
        listedChanges++;
        records.subList(held(recordsBefore), records.size()).clear();
        versions.subList(versionsBefore, versions.size()).clear();
    }

    /**
     * Drops records a statement captured as it wrote, which is then undone: the ones no read consumed yet, wherever
     * other sessions' records stand among them.
     *
     * @param captured the records, told by identity
     */
    public synchronized void dropCaptured(final Set<StreamRecord> captured) {
        final List<StreamRecord> kept = new ArrayList<>(records.size());
        final int unconsumed = Math.max(0, held(currentOffset));
        for (int i = 0; i < records.size(); i++) {
            if (i < unconsumed || !captured.contains(records.get(i))) {
                kept.add(records.get(i));
            }
        }
        if (kept.size() == records.size()) {
            return;
        }
        changeCount++;
        listedChanges++;
        records.clear();
        records.addAll(kept);
    }

    /**
     * The versions past the stream's offset, the oldest first, as SYSTEM$STREAM_BACKLOG lists them: by their places
     * among the offsets, versions of one place in the order they were written.
     *
     * @return the versions
     */
    public List<StreamVersion> getPendingVersions() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            final List<StreamVersion> pending = new ArrayList<>();
            for (final StreamVersion version : versions) {
                if (version.getSequence() > offsetSequence) {
                    // Behind every version of its place or an earlier one: the last, but where DML applies at once
                    // and a transaction committed after one whose statement ran later.
                    int at = pending.size();
                    while (at > 0 && pending.get(at - 1).getSequence() > version.getSequence()) {
                        at--;
                    }
                    pending.add(at, version);
                }
            }
            return pending;
        }
    }

    private void dropConsumedVersions() {
        for (int i = versions.size() - 1; i >= 0; i--) {
            if (versions.get(i).getSequence() <= offsetSequence) {
                versions.remove(i);
            }
        }
    }

    /**
     * How many change records the stream holds: those from its offset on, the consumed ones being dropped as the offset
     * passes them.
     *
     * @return the records held
     */
    public int heldRecordCount() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            return records.size();
        }
    }

    /** Total records ever captured (consumed + unconsumed): the window a read outside any transaction ends at. */
    public long recordCount() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            return captured();
        }
    }

    /** {@link #recordCount} for the stream's own steps, which note no read. */
    private long captured() {
        return discarded + records.size();
    }

    @Override
    public long changeCount() {
        return changeCount;
    }

    /**
     * How many of the records were captured before a moment: a read inside a transaction that began at it lists the
     * changes up to there, and the changes committed since, by any session, wait for a later read (live-verified).
     *
     * @param sequence the snapshot number the transaction began at
     * @return the records captured before it, never fewer than the consumed ones
     */
    public long recordsBefore(final long sequence) {
        RowReads.reading(this);
        synchronized (this) {
            final long cut = capturedBefore(sequence);
            final ReadMark mark = StatementReadSet.mark(this);
            if (mark == null) {
                StatementReadSet.note(this, new StreamCut(this, sequence, cut, listedChanges));
            } else if (!(mark instanceof StreamCut) || !((StreamCut) mark).endsAt(sequence, cut)) {
                StatementReadSet.note(this);
            }
            return cut;
        }
    }

    private long capturedBefore(final long sequence) {
        long cut = captured();
        while (cut > currentOffset && records.get(held(cut - 1)).getSequence() >= sequence) {
            cut--;
        }
        return cut;
    }

    /**
     * How many of the records were captured by the end of the first commit past the offset: what a reader that takes
     * the changes commit by commit reads next.
     *
     * @return the records captured by then, the consumed ones among them; as many as were consumed where none waits
     */
    public synchronized long firstCommitCut() {
        final long end = captured();
        long cut = currentOffset;
        while (cut < end && (cut == currentOffset
                || records.get(held(cut)).getSequence() == records.get(held(cut - 1)).getSequence())) {
            cut++;
        }
        return cut;
    }

    /**
     * Where an offset past the first {@code cut} records falls among the snapshots: before the first change not
     * among them.
     *
     * @param cut how many records lie before the offset
     * @return the number
     */
    public synchronized long offsetPast(final long cut) {
        return cut < captured() ? records.get(held(cut)).getSequence() - 1 : SnapshotSequence.mark();
    }

    /**
     * Whether a read ending at the records captured before a moment would list now what it listed when it was
     * made: the offset, the initial rows and the records as they were, and no record added before that moment.
     *
     * @param sequence the snapshot number the read ended before
     * @param cut      the records captured before it, as the read found them
     * @param listed   the count of changes to what such a read lists, as the read found it
     * @return true when the read stands
     */
    synchronized boolean standsAsCut(final long sequence, final long cut, final long listed) {
        return listedChanges == listed && capturedBefore(sequence) == cut;
    }

    /** Notes a read of the records up to {@code cut}: by the statement's mark where it ends there, else by count. */
    private void noteReadUpTo(final long cut) {
        final ReadMark mark = StatementReadSet.mark(this);
        if (!(mark instanceof StreamCut) || !((StreamCut) mark).endsAt(cut)) {
            StatementReadSet.note(this);
        }
    }

    /**
     * Consume the changes a transaction's reads listed: advance the offset to {@code cut}, the records captured before
     * the transaction began, and no further. The changes committed since, the transaction's own among them, stay for
     * the next read (live-verified).
     *
     * @param cut      the records the reads ended at
     * @param sequence the snapshot number the transaction began at, where the offset now falls among the snapshots
     */
    public synchronized void consumeTo(final long cut, final long sequence) {
        changeCount++;
        listedChanges++;
        lastConsumedAt = StatementClock.hostLocal();
        if (initialRecords != null) {
            initialRecords = null;
            return;
        }
        offsetSequence = Math.max(offsetSequence, sequence);
        dropConsumedVersions();
        if (cut > currentOffset) {
            currentOffset = Math.min(cut, captured());
            discardConsumed();
        }
    }

    /** Owning role; defaults to SYSADMIN until stamped with the creating role at CREATE. */
    private String owner = "SYSADMIN";

    // Bare (upper-case) names of the base table(s) backing a VIEW-sourced stream — change capture
    // matches DML against any of them. A simple view has one; a UNION ALL view has one per branch.
    // Empty for TABLE-sourced streams.
    private final List<String> baseTableNames = new ArrayList<>();

    /** First base table, or null if none — kept for callers and persistence that assume a single table. */
    public String getBaseTableName() {
        return baseTableNames.isEmpty() ? null : baseTableNames.get(0);
    }

    public void setBaseTableName(final String baseTableName) {
        baseTableNames.clear();
        if (baseTableName != null) {
            baseTableNames.add(baseTableName);
        }
    }

    /** All base tables backing a VIEW-sourced stream (one per UNION ALL branch); empty for table streams. */
    public List<String> getBaseTableNames() {
        return baseTableNames;
    }

    public void setBaseTableNames(final List<String> names) {
        baseTableNames.clear();
        if (names != null) {
            baseTableNames.addAll(names);
        }
    }

    @Override
    public String getName() {
        return name;
    }

    public String getOwner() {
        return owner;
    }

    public void setOwner(final String owner) {
        this.owner = owner;
    }

    public String getSourceTableName() {
        return sourceTableName;
    }

    /**
     * Re-spells the recorded source after its table was renamed or moved, so a snapshot or a clone binds the
     * stream to the same table again.
     *
     * @param sourceTableName the table's name now, read from where the stream lives
     */
    public void setSourceTableName(final String sourceTableName) {
        this.sourceTableName = sourceTableName;
    }

    /** The table this table stream is bound to, or null while it is not bound yet. */
    public Table getSourceTable() {
        return sourceTable;
    }

    @Override
    public ReentrantReadWriteLock rowsLock() {
        return rowsLock;
    }

    /** Binds this table stream to its table. */
    public void bindSourceTable(final Table table) {
        this.sourceTable = table;
    }

    /** The view this view stream is bound to, or null while it is not bound yet. */
    public View getSourceView() {
        return sourceView;
    }

    /** Binds this view stream to its view, which it follows through a rename or a move. */
    public void bindSourceView(final View view) {
        this.sourceView = view;
    }

    /** The tables this view stream is bound to, or null while it is not bound yet. */
    public List<Table> getBaseTables() {
        return baseTables;
    }

    /** Binds this view stream to the tables its view reads, in the order its view's query names them. */
    public void bindBaseTables(final List<Table> tables) {
        this.baseTables = tables == null ? null : new ArrayList<>(tables);
    }

    /**
     * Binds this view stream to the tables its view's names read now in place of the tables it read: ones dropped or
     * replaced while it held no change it had not read, or ones the names no longer read. It reads those from then
     * on, its offset where it was, and the changes it held are dropped.
     *
     * @param tables the tables, in the order its view's query names them
     */
    public synchronized void restartOn(final List<Table> tables) {
        changeCount++;
        listedChanges++;
        bindBaseTables(tables);
        rebound = true;
        // Listed as reading those tables under the names they have from then on, renamed too (live-verified).
        shownTables = new ArrayList<>(tables);
        initialRecords = null;
        currentOffset = captured();
        discardConsumed();
        versions.clear();
        stale = false;
    }

    /**
     * Lists this view stream as reading the tables its view's names read now, while it keeps the changes it has not
     * read of the tables it was bound to, and reads those tables still (live-verified: after UNDROP brings one back the
     * stream reads its changes, while SHOW STREAMS lists the table that replaced it, renamed or not).
     *
     * @param tables the tables, in the order its view's query names them
     */
    public void showOn(final List<Table> tables) {
        shownTables = new ArrayList<>(tables);
    }

    /** @return the tables a re-bind that kept the stream's changes lists it as reading, or null */
    public List<Table> getShownTables() {
        return shownTables;
    }

    /**
     * Whether this view stream was re-bound to tables that replaced the ones it read: its range then begins before
     * the time those tables tracked changes from (see StreamSources#trackingGapOf).
     *
     * @return true for such a stream
     */
    public boolean isRebound() {
        return rebound;
    }

    /** Marks this stream re-bound, as a restored one whose snapshot says so. */
    public void markRebound() {
        rebound = true;
    }

    /**
     * Whether this stream holds a version a commit wrote of a table after a point.
     *
     * @param baseTable the table, {@code DB.SCHEMA.TABLE}
     * @param sequence  the point
     * @return true when one of its pending versions of that table comes after it
     */
    public boolean holdsVersionAfter(final String baseTable, final long sequence) {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            for (final StreamVersion version : versions) {
                if (version.getSequence() > sequence && baseTable.equalsIgnoreCase(version.getBaseTable())) {
                    return true;
                }
            }
            return false;
        }
    }

    public StreamSourceType getSourceType() {
        return sourceType;
    }

    public StreamType getStreamType() {
        return streamType;
    }

    public boolean isShowInitialRows() {
        return showInitialRows;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** When a consuming statement last moved the stream's offset, or null before any did. */
    public LocalDateTime getLastConsumedAt() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            return lastConsumedAt;
        }
    }

    /**
     * Put back when the stream was last consumed, as a snapshot recorded it; a null keeps none.
     *
     * @param consumed the recorded time, or null
     */
    public void restoreLastConsumedAt(final LocalDateTime consumed) {
        lastConsumedAt = consumed;
    }

    /**
     * Put back when this object was created, as a snapshot recorded it, so an engine clone or a restore reports the
     * original creation time. A null, from a snapshot that never recorded it, keeps the time it was rebuilt.
     *
     * @param created the recorded creation time, or null
     */
    public void restoreCreatedTime(final LocalDateTime created) {
        if (created != null) {
            this.createdAt = created;
        }
    }

    public long getCurrentOffset() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            return currentOffset;
        }
    }

    public boolean isStale() {
        return stale;
    }

    public void setStale(final boolean stale) {
        this.stale = stale;
    }

    /**
     * Whether the stream is a table stream cloned with its schema or database after its table went: the clone has no
     * table to read, and says so where it is read, listed and described (live-verified).
     */
    public boolean isLostInClone() {
        return lostInClone;
    }

    /** Mark the stream lost in the clone that made it: stale, and bound to no table, whatever later takes the name. */
    public void markLostInClone() {
        this.lostInClone = true;
        this.stale = true;
    }

    public int getUnconsumedCount() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            if (initialRecords != null) {
                return initialRecords.size();
            }
            return (int) (captured() - currentOffset);
        }
    }

    /**
     * Whether SYSTEM$STREAM_HAS_DATA answers TRUE: the stream lists changes, or a table it reads took a version past
     * its offset that counts as data (see StreamVersion#countsAsData), a change the stream may not list among them - a
     * DELETE under an APPEND_ONLY stream that left rows, a row a view does not show. The function diffs the tables'
     * versions, not the stream's rows (documented; live-verified), so it may answer TRUE where a read lists nothing.
     *
     * @return whether the stream has data
     */
    public boolean hasData() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            if (getUnconsumedCount() > 0) {
                return true;
            }
            final boolean appendOnly = streamType != StreamType.STANDARD;
            for (final StreamVersion version : getPendingVersions()) {
                if (version.countsAsData(appendOnly)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Whether the stream has data as {@link #hasData} answers it, leaving out the changes of some of its tables: the
     * tables a session reads in their place answer for themselves (a temporary table hiding one of a view's tables).
     *
     * @param skippedTables the bare upper-case names of the tables left out, as change records are tagged
     * @param skippedKeys   their {@code DB.SCHEMA.TABLE} names, upper case, as versions name them
     * @return whether the other tables' changes count as data
     */
    public boolean hasDataBeside(final Set<String> skippedTables, final Set<String> skippedKeys) {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            if (initialRecords != null) {
                return !initialRecords.isEmpty();
            }
            for (final StreamRecord record : getUnconsumedRecords()) {
                if (record.getSourceTable() == null
                        || !skippedTables.contains(record.getSourceTable().toUpperCase(Locale.ROOT))) {
                    return true;
                }
            }
            final boolean appendOnly = streamType != StreamType.STANDARD;
            for (final StreamVersion version : getPendingVersions()) {
                if ((version.getBaseTable() == null
                        || !skippedKeys.contains(version.getBaseTable().toUpperCase(Locale.ROOT)))
                        && version.countsAsData(appendOnly)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** The initial rows pending before the first consumption, or null when none are. */
    public List<StreamRecord> getInitialRecords() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            return initialRecords;
        }
    }

    /** Hold the rows the stream reports until its first consumption, instead of its changes. */
    public synchronized void setInitialRecords(final List<StreamRecord> rows) {
        changeCount++;
        listedChanges++;
        initialRecords = rows == null ? null : new ArrayList<>(rows);
    }

    /** Where the offset falls in the order table snapshots are taken in. */
    public long getOffsetSequence() {
        RowReads.reading(this);
        synchronized (this) {
            StatementReadSet.note(this);
            return offsetSequence;
        }
    }

    /**
     * Puts back where the offset fell, as a snapshot of the stream recorded it: a clone, a checkpoint's restore and a
     * write-ahead log's recovery restore the tables' snapshots under their own numbers, which the offset is read
     * against, and snapshots taken after the restore are numbered past it.
     *
     * @param sequence the offset's place, a number {@link SnapshotSequence#mark()} gave
     */
    public void restoreOffsetSequence(final long sequence) {
        offsetSequence = sequence;
        SnapshotSequence.advancePast(sequence);
    }

    /** A dynamic-table stream's image of the table's rows at the last refresh it saw, or null. */
    public List<List<Object>> getRefreshImage() {
        return refreshImage;
    }

    /**
     * The number the stream's last change of a source no DML writes was given: a refresh of a dynamic table whose rows
     * are not known by identity, or of a stage's directory, numbers its changes, and a change of the same number would
     * be taken for the same row. An engine that restores the stream goes on from here.
     *
     * @return the number, or 0 where none was given
     */
    public synchronized long getChangesNumbered() {
        return changesNumbered;
    }

    /** Keeps the number given last (see {@link #getChangesNumbered}). */
    public synchronized void setChangesNumbered(final long number) {
        this.changesNumbered = number;
    }

    /**
     * Whether the stream's image is known to hold the very rows of a refresh: it was taken from that refresh, or from
     * one that holds the same lists. The refresh then changes nothing for the stream.
     *
     * @param refresh a refresh of the stream's dynamic table
     * @return false where the two must be compared
     */
    public boolean imageHoldsRowsOf(final DynamicTableRefresh refresh) {
        final DynamicTableRefresh of = refreshImageOf;
        return of != null && of.holdsSameAs(refresh);
    }

    /** Notes the refresh the image just set holds the rows of (see {@link #imageHoldsRowsOf}). */
    public void setRefreshImageOf(final DynamicTableRefresh refresh) {
        this.refreshImageOf = refresh;
    }

    public void setRefreshImage(final List<List<Object>> refreshImage) {
        this.refreshImage = refreshImage;
        this.refreshImageIds = null;
        this.refreshImageOf = null;
    }

    /**
     * A dynamic-table stream's image with each row's identity, in its order (see
     * {@link DynamicTableRefresh#getRowIds()}).
     *
     * @param refreshImage the rows
     * @param ids          their identities, or null when not known
     */
    public void setRefreshImage(final List<List<Object>> refreshImage, final List<String> ids) {
        this.refreshImage = refreshImage;
        this.refreshImageOf = null;
        this.refreshImageIds = ids == null || refreshImage == null || ids.size() != refreshImage.size() ? null
            : new ArrayList<>(ids);
    }

    /** The identities of the image's rows, in its order, or null when not known. */
    public List<String> getRefreshImageIds() {
        return refreshImageIds;
    }

    public String getComment() {
        return comment;
    }

    public void setComment(final String comment) {
        this.comment = comment;
    }
    /**
     * Takes over another stream's pending changes and offset, as a stream created AT another stream's offset
     * does — its initial rows and its refresh image stay its own.
     */
    public void inheritChanges(final Stream source) {
        records.clear();
        records.addAll(source.records);
        discarded = source.discarded;
        currentOffset = source.currentOffset;
        stale = source.stale;
        rebound = source.rebound;
        offsetSequence = source.offsetSequence;
        versions.clear();
        versions.addAll(source.versions);
    }

    /** Takes over another stream's pending changes and offset, as a clone of that stream does. */
    public void inheritOffset(final Stream source) {
        records.clear();
        records.addAll(source.records);
        discarded = source.discarded;
        currentOffset = source.currentOffset;
        stale = source.stale;
        rebound = source.rebound;
        offsetSequence = source.offsetSequence;
        versions.clear();
        versions.addAll(source.versions);
        initialRecords = source.initialRecords == null ? null : new ArrayList<>(source.initialRecords);
        refreshImageOf = null;
        refreshImage = source.refreshImage == null ? null : new ArrayList<>(source.refreshImage);
        refreshImageIds = source.refreshImageIds == null ? null : new ArrayList<>(source.refreshImageIds);
        changesNumbered = source.changesNumbered;
        lastConsumedAt = source.lastConsumedAt;
    }

    /** Object tags applied via ALTER ... SET TAG (canonical upper-cased tag name -&gt; value). */
    private final Map<String, String> tags = new LinkedHashMap<>();

    @Override
    public void setTag(final String tagName, final String value) {
        tags.put(tagName.toUpperCase(Locale.ROOT), value);
    }

    @Override
    public void unsetTag(final String tagName) {
        tags.remove(tagName.toUpperCase(Locale.ROOT));
    }

    @Override
    public String getTagValue(final String tagName) {
        return tags.get(tagName.toUpperCase(Locale.ROOT));
    }

    @Override
    public Map<String, String> getTagValues() {
        return new LinkedHashMap<>(tags);
    }
}
