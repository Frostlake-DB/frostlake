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

package dev.frostlake.storage;

import dev.frostlake.executor.StatementClock;
import dev.frostlake.executor.ValueComparisons;
import dev.frostlake.metastore.EnforcedKey;
import dev.frostlake.metastore.HybridKeys;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.TableStructure;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.VariantType;
import dev.frostlake.values.ExactValues;
import dev.frostlake.values.FloatOriginNode;
import dev.frostlake.values.ScaledDecimalNode;
import dev.frostlake.values.ValueRange;
import dev.frostlake.values.VariantValue;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class TableStorage implements RowsLocked {
    private final StorageEngine engine; // reference to parent for config flags
    private final Table metadata;
    private final ReentrantReadWriteLock rowsLock = new ReentrantReadWriteLock();
    private final List<Row> rows;
    /** The rows' own list under {@link #rows}' lock, which knows where it was changed since the last snapshot. */
    private final TrackedList<Row> trackedRows = new TrackedList<Row>();
    /** The values the columns were written lately, one object for each (see {@link #sharing}). */
    private final SharedCells sharedCells = new SharedCells();
    /** The row identities' own list, as {@link #trackedRows} is the rows'. */
    private final TrackedIds trackedIds = new TrackedIds();
    /** The lists last taken of the rows - by a snapshot, a look or a scan - which the next shares what has not changed since with. */
    private ChunkedList<Row> lastTakenRows;
    private ChunkedIds lastTakenIds;
    /** The list of rows the last snapshot took: what the next one's copied rows are counted against. */
    private ChunkedList<Row> lastSnapshotRows;
    /** Where the row of each primary-key value stands, by the value as values compare; see {@link #primaryKeyOf}. */
    private final Map<Object, Integer> primaryKeyIndex;
    /** The primary key's columns {@link #primaryKeyIndex} was built for: the key may be added, dropped or renamed. */
    private volatile List<String> indexedKey = Collections.emptyList();

    // Stable, monotonic per-row identity, index-aligned with `rows`, drawn from the engine's one sequence
    // (StorageEngine#nextRowId). Lets a transaction reference a specific row across other mutations WITHOUT
    // positional indices — the foundation for the write-set / deferred-apply transaction model (see
    // transaction.TransactionWriteSet) — and is what a stream and a CHANGES clause spell as METADATA$ROW_ID
    // (see StreamRowIds). Reassigned on reload, the restored snapshots' along with the rows'.
    private final List<Long> rowIds = Collections.synchronizedList(trackedIds);

    // When this storage came into being — the lower bound of its time-travel history. A real
    // account refuses AT/BEFORE points before the object's creation. It is the creating statement's
    // instant, as the snapshots' stamps are: a replayed statement that reads the table at its recorded
    // CURRENT_TIMESTAMP() then finds it there, as the original statement did. A restored engine puts back
    // the one its snapshot saved, with the snapshots (restoreHistory).
    private volatile long createdMillis = StatementClock.instant().toEpochMilli();
    // Where this storage's creation falls in the order snapshots are taken in: a point with a lower number
    // came before the table.
    private volatile long createdSequence = SnapshotSequence.next();

    /**
     * The rolling window of time-travel snapshots, at most {@link #MAX_SNAPSHOTS} of them. The retention period is not
     * applied here but where a point is read (QueryExecutor), which refuses one older than the table's
     * DATA_RETENTION_TIME_IN_DAYS: a stream's offset still reads the snapshot it stands on past that, as an account
     * extends retention for a stream not yet consumed.
     */
    private final CopyOnWriteArrayList<TableSnapshot> snapshots =
        new CopyOnWriteArrayList<>();
    // How many writes the rows have taken, and the mark drawn when they had taken markedWrites (see writeMark).
    private final AtomicLong writes = new AtomicLong();
    /** Whether a statement is part-way through applying its changes (see {@link #beginApply}). */
    private volatile boolean applying;
    /** Each column's statistics as last drawn (see {@link #columnRange}). */
    private final Map<Integer, StoredColumnFact<ValueRange>> columnRanges = new ConcurrentHashMap<>();
    /** Each column's least and greatest value as last drawn (see {@link #columnBounds}). */
    private final Map<Integer, StoredColumnFact<List<Object>>> columnBounds = new ConcurrentHashMap<>();
    /** What else the rows say for a plan, by what was asked of them, each as last drawn (see {@link #columnFact}). */
    private final Map<String, StoredColumnFact<Object>> columnFacts = new ConcurrentHashMap<>();
    /** The most facts {@link #columnFact} keeps of one table, beside those of its columns, before it starts afresh. */
    private static final int MAX_COLUMN_FACTS = 128;
    /** The facts {@link #columnFact} keeps for each column of a table beside the {@link #MAX_COLUMN_FACTS}. */
    private static final int FACTS_OF_A_COLUMN = 4;
    // The facts this thread's statements have drawn from a table's every row so far (see factsDrawn).
    private static final ThreadLocal<long[]> FACTS_DRAWN = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };
    // The rows this thread's statements have read for such facts so far (see factRowsRead).
    private static final ThreadLocal<long[]> FACT_ROWS_READ = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };
    private long markedWrites = -1;
    private long writeMark;
    private static final int MAX_SNAPSHOTS = 200;
    /** The snapshots the window keeps whatever they hold: the table as it stands and as the last write found it. */
    private static final int KEPT_SNAPSHOTS = 2;
    // Per snapshot, oldest first and guarded with the snapshots: the rows it copied rather than shared, and their sum.
    private final ArrayList<Integer> snapshotCopies = new ArrayList<>();
    private long retainedCopies;
    /** Set once the window dropped a snapshot: the history before the oldest one kept is gone. */
    private volatile boolean historyEvicted;

    /** What the last checkpoint wrote of the table, or null; and the table this one was cloned from. */
    private volatile WrittenRows writtenRows;
    private volatile WeakReference<TableStorage> clonedFrom;

    /** Which of the table's rows a checkpoint wrote and where they lie; null where none did. */
    public WrittenRows writtenRows() {
        return writtenRows;
    }

    /**
     * Notes what a checkpoint wrote, once it is the one a restart begins with.
     *
     * @param written the rows and their places
     */
    public void setWrittenRows(final WrittenRows written) {
        writtenRows = written;
    }

    /** The storage whose rows a clone was filled with, where that is known and still held. */
    public TableStorage clonedFrom() {
        final WeakReference<TableStorage> from = clonedFrom;
        return from == null ? null : from.get();
    }

    /** The snapshots of the table's time-travel window, oldest first: what a snapshot of the engine's state keeps. */
    public List<TableSnapshot> historySnapshots() {
        StatementReadSet.note(this);
        return new ArrayList<>(snapshots);
    }

    /** When the table's history starts: no point before it reads the table. */
    public long historyStartMillis() {
        return createdMillis;
    }

    /** Where the table's history starts in the order snapshots are taken in. */
    public long historyStartSequence() {
        return createdSequence;
    }

    /** Whether the window dropped snapshots, so the history before the oldest one kept is gone. */
    public boolean isHistoryEvicted() {
        return historyEvicted;
    }

    /** A row identity no row of the engine has had, for a row only the restored history holds. */
    public long freshRowId() {
        return engine.nextRowId();
    }

    /**
     * Puts back the time-travel history a snapshot of an engine's state carried, on storage just filled with the
     * table's rows: a clone, a checkpoint's restore and a write-ahead log's recovery read the table at a point
     * before the copy as the engine they copy did. Numbers drawn after the restore follow the history's own.
     *
     * @param startMillis   when the table's history starts
     * @param startSequence where it starts in the order snapshots are taken in
     * @param evicted       whether the window had dropped snapshots
     * @param restored      the snapshots, oldest first, their row identities those of the rows stored now
     */
    public void restoreHistory(final long startMillis, final long startSequence, final boolean evicted,
                               final List<TableSnapshot> restored) {
        synchronized (snapshots) {
            createdMillis = startMillis;
            createdSequence = startSequence;
            historyEvicted = evicted;
            snapshots.clear();
            snapshots.addAll(restored);
            snapshotCopies.clear();
            retainedCopies = 0;
            for (final TableSnapshot snapshot : restored) {
                snapshotCopies.add(Integer.valueOf(snapshot.ownRows()));
                retainedCopies += snapshot.ownRows();
            }
        }
        SnapshotSequence.advancePast(startSequence);
        for (final TableSnapshot snapshot : restored) {
            SnapshotSequence.advancePast(snapshot.sequence);
        }
    }

    /**
     * Goes on from the history of the storage this one replaces under the same table: a refresh of a secondary
     * database puts the table's rows in a storage of their own. The lists of the rows both hold are shared, as they
     * are between two snapshots of one storage.
     *
     * @param before   the storage replaced
     * @param versions its snapshots, oldest first, their rows in this table's columns
     */
    public void continueHistory(final TableStorage before, final List<TableSnapshot> versions) {
        restoreHistory(before.createdMillis, before.createdSequence, before.historyEvicted, versions);
        final TableSnapshot last = versions.get(versions.size() - 1);
        if (!(last.rows instanceof ChunkedList) || !(last.rowIds instanceof ChunkedIds)) {
            return;
        }
        @SuppressWarnings("unchecked")
        final ChunkedList<Row> lastRows = (ChunkedList<Row>) last.rows;
        rowsState();
        synchronized (rows) {
            synchronized (rowIds) {
                lastTakenRows = ChunkedList.sharing(lastTakenRows, lastRows);
                lastTakenIds = ChunkedIds.sharing(lastTakenIds, (ChunkedIds) last.rowIds);
                lastSnapshotRows = lastRows;
            }
        }
    }

    /** The earliest instant the table's next snapshot may carry: its creation's, or the last snapshot's. */
    long earliestSnapshotMillis() {
        synchronized (snapshots) {
            return snapshots.isEmpty() ? createdMillis
                : Math.max(createdMillis, snapshots.get(snapshots.size() - 1).epochMillis);
        }
    }

    /**
     * Force a snapshot now (called after each DML operation).
     *
     * <p>Stamped with the committing statement's instant rather than the wall clock, so a replay stamps the
     * snapshots the original run stamped and a point read from CURRENT_TIMESTAMP() resolves the same in both. A
     * stamp is never earlier than the table's creation or than the snapshot before it: concurrent statements
     * commit in an order their instants need not follow, and the snapshots must stay in order.
     *
     * @param sequence the number of the commit, the same for every table it changed
     * @param instant  its instant, the same for every one too and none's {@link #earliestSnapshotMillis} later
     */
    void takeSnapshot(final long sequence, final long instant) {
        // A POINTER copy suffices: no write path mutates a stored row in place — UPDATE installs
        // replacement rows (replaceRow), INSERT/DELETE add/remove whole rows — so a snapshot's
        // rows are frozen by construction.
        // What the statement left as it was is not copied again: the lists share their unchanged chunks with the
        // lists the snapshot before them took (see ChunkedList).
        final List<Row> taken;
        final List<Long> takenIds;
        final int copied;
        synchronized (rows) {
            synchronized (rowIds) {
                // Counted against the snapshot before, whichever lists a look or a scan took in between.
                final ChunkedList<Row> before = lastSnapshotRows;
                lastTakenRows = ChunkedList.of(trackedRows, lastTakenRows, trackedRows.takeChangedFrom());
                copied = lastTakenRows == before ? 0 : before == null ? lastTakenRows.size()
                    : lastTakenRows.size() - lastTakenRows.leadingSharedWith(before);
                lastSnapshotRows = lastTakenRows;
                lastTakenIds = ChunkedIds.of(trackedIds, lastTakenIds, trackedIds.takeChangedFrom());
                taken = lastTakenRows;
                takenIds = lastTakenIds;
            }
        }
        // The shape the rows are in, recorded first if a change to it went unrecorded; shared, never copied per write.
        final TableStructure layout = metadata.currentStructure();
        synchronized (snapshots) {
            final long now = Math.max(instant, earliestSnapshotMillis());
            snapshots.add(new TableSnapshot(now, sequence, taken, takenIds, layout, null));
            snapshotCopies.add(Integer.valueOf(copied));
            retainedCopies += copied;
            StatementClock.committed(now);
            // The window is bounded by count and by the rows it holds: a statement that replaces every row of a large
            // table keeps a copy of each, so a few such statements fill it.
            final int maxRetained = engine.getMaxRetainedRows();
            boolean dropped = false;
            while (snapshots.size() > MAX_SNAPSHOTS
                    || snapshots.size() > KEPT_SNAPSHOTS && retainedCopies > maxRetained) {
                snapshots.remove(0);
                retainedCopies -= snapshotCopies.remove(0).intValue();
                dropped = true;
            }
            if (dropped) {
                historyEvicted = true;
                // No point reaches back past the oldest snapshot kept, so neither do the shapes before it.
                metadata.forgetStructureBefore(snapshots.get(0).sequence);
            }
        }
    }

    /**
     * The rows as they stand now with their identities, as lists that never change: what a reader keeps to tell
     * later which rows a write added, removed or rewrote (see {@link TableRowsDiff}). The lists share their
     * unchanged chunks with the ones taken before them, a snapshot's included, and the next snapshot shares them in
     * turn; no row is copied.
     *
     * @return the rows and their identities
     */
    public TableRowsState rowsState() {
        StatementReadSet.note(this);
        synchronized (rows) {
            synchronized (rowIds) {
                lastTakenRows = ChunkedList.of(trackedRows, lastTakenRows, trackedRows.takeChangedFrom());
                lastTakenIds = ChunkedIds.of(trackedIds, lastTakenIds, trackedIds.takeChangedFrom());
                return new TableRowsState(this, lastTakenRows, lastTakenIds);
            }
        }
    }

    /**
     * Whether the table's history at a point is gone: the window has dropped snapshots, and the point falls
     * before the oldest snapshot it kept. A read there would find nothing and answer an empty table that never
     * was, so it is refused like a point outside the retention period.
     *
     * @param targetMillis the point
     * @param isBefore     whether the read is BEFORE the point, which also needs the snapshot before it
     * @return whether the history at the point is gone
     */
    public boolean historyEvictedAt(final long targetMillis, final boolean isBefore) {
        if (!historyEvicted) {
            return false;
        }
        final long oldest = snapshots.get(0).epochMillis;
        return isBefore ? targetMillis <= oldest : targetMillis < oldest;
    }

    /**
     * {@link #historyEvictedAt} for a point given by the order snapshots are taken in.
     *
     * @param sequence a number from {@link SnapshotSequence#current()}
     * @return whether the history at the point is gone
     */
    public boolean historyEvictedUpTo(final long sequence) {
        return historyEvicted && sequence < snapshots.get(0).sequence;
    }

    /** Return the snapshot whose timestamp is closest to (but not after) targetMillis. */
    public TableSnapshot snapshotAt(final long targetMillis) {
        StatementReadSet.note(this);
        TableSnapshot best = null;
        for (final TableSnapshot s : snapshots) {
            if (s.epochMillis <= targetMillis) {
                best = s;
            } else {
                break;
            }
        }
        return best;
    }

    /**
     * The latest snapshot at or below a sequence number — the table as it stood once the snapshot that drew the
     * number was taken, whatever the clock read.
     *
     * @param sequence a number from {@link SnapshotSequence#current()}
     * @return the snapshot, or null when none is that old
     */
    public TableSnapshot snapshotUpTo(final long sequence) {
        StatementReadSet.note(this);
        TableSnapshot best = null;
        for (final TableSnapshot s : snapshots) {
            if (s.sequence <= sequence) {
                best = s;
            } else {
                break;
            }
        }
        return best;
    }

    /** Return the snapshot just BEFORE targetMillis (exclusive). */
    public TableSnapshot snapshotBefore(final long targetMillis) {
        StatementReadSet.note(this);
        TableSnapshot best = null;
        for (final TableSnapshot s : snapshots) {
            if (s.epochMillis < targetMillis) {
                best = s;
            } else {
                break;
            }
        }
        return best;
    }

    /** Return offset seconds ago from now. */
    public TableSnapshot snapshotAtOffset(final long offsetSeconds) {
        StatementReadSet.note(this);
        return snapshotAt(StatementClock.instant().toEpochMilli() - offsetSeconds * 1000L);
    }

    public List<TableSnapshot> getSnapshots() {
        StatementReadSet.note(this);
        return Collections.unmodifiableList(snapshots);
    }

    /** Epoch millis of this storage's creation — the earliest reachable time-travel point. */
    public long getCreatedMillis() {
        return createdMillis;
    }

    /** Where this storage's creation falls in the order snapshots are taken in; see {@link SnapshotSequence}. */
    public long getCreatedSequence() {
        return createdSequence;
    }

    /**
     * The lock on the table's rows, for the requests of an engine whose sessions apply their changes beside each
     * other: a statement that applies changes to the table takes it alone, and a request that holds the engine's
     * data still while it reads shares it (see {@link RowReads}).
     *
     * @return the lock
     */
    @Override
    public ReentrantReadWriteLock rowsLock() {
        return rowsLock;
    }

    public TableStorage(final StorageEngine engine, final Table metadata) {
        this.engine = engine;
        this.metadata = metadata;
        this.rows = Collections.synchronizedList(trackedRows);
        this.primaryKeyIndex = new ConcurrentHashMap<>();
        // The table's history of shapes starts with its rows: a clone as of a point before any DDL takes this one.
        metadata.seedStructure(createdMillis, createdSequence);
    }

    /**
     * A snapshot's rows laid out in a shape of the table's: each column is found in the shape the snapshot was taken
     * in by its position, which a column keeps for life. A column renamed or retyped in between keeps its values, one
     * dropped in between is left out, and one added in between is NULL: a column added while the table holds rows
     * takes a snapshot of its own as the ADD ends, so one added without one was added to a table with no rows.
     *
     * @param snapshot the snapshot
     * @param shape    the shape to lay the rows out in, or null for the table's current columns
     * @return the rows
     */
    public static List<Row> rowsIn(final TableSnapshot snapshot, final TableStructure shape) {
        if (shape == null || snapshot.layout == null) {
            return new ArrayList<>(snapshot.rows);
        }
        if (shape == snapshot.layout) {
            return new ArrayList<>(snapshot.asTakenRows);
        }
        final List<TableColumn> from = snapshot.layout.getColumns();
        final List<TableColumn> to = shape.getColumns();
        final int[] slots = new int[to.size()];
        for (int i = 0; i < to.size(); i++) {
            slots[i] = -1;
            for (int j = 0; j < from.size(); j++) {
                if (from.get(j).getOrdinalPosition() == to.get(i).getOrdinalPosition()) {
                    slots[i] = j;
                    break;
                }
            }
        }
        final List<Row> laidOut = new ArrayList<>(snapshot.asTakenRows.size());
        for (final Row row : snapshot.asTakenRows) {
            final List<Object> values = new ArrayList<>(slots.length);
            for (final int slot : slots) {
                values.add(slot >= 0 && slot < row.size() ? row.getValue(slot) : null);
            }
            laidOut.add(Row.of(values));
        }
        return laidOut;
    }

    public void insert(final Row written) {
        insertAs(written, -1, true);
    }

    /**
     * Adds rows whose keys are judged already (see {@link #requireApplicable}): a COMMIT's, which looks for a key
     * another row holds before it writes any. They are one write of the table.
     *
     * @param added the rows
     */
    void appendAll(final List<Row> added) {
        if (added.isEmpty()) {
            return;
        }
        writing();
        for (final Row row : added) {
            store(row, -1, false);
        }
        written();
    }

    /**
     * Stores a clone's rows under their source's identities: a stream on a clone reports the METADATA$ROW_ID a
     * stream on its source reports for the rows that stood when the clone was made (documented). Rows whose identities
     * are not known take new ones.
     *
     * <p>The clone holds the source's row objects themselves: a stored row is never changed in place (see
     * {@link #replaceRow}), so the two tables share each row until one of them writes it.
     *
     * @param copied the rows
     * @param ids    their identities in the source, index-aligned, or null
     */
    public void insertCloned(final List<Row> copied, final List<Long> ids) {
        insertCloned(copied, ids, null);
    }

    /**
     * {@link #insertCloned(List, List)}, naming the storage the rows are of: a checkpoint finds there where they lie.
     *
     * @param copied the rows
     * @param ids    their identities in the source, index-aligned, or null
     * @param source the source's storage, or null
     */
    public void insertCloned(final List<Row> copied, final List<Long> ids, final TableStorage source) {
        clonedFrom = source == null ? null : new WeakReference<TableStorage>(source);
        final boolean identified = ids != null && ids.size() == copied.size();
        for (int i = 0; i < copied.size(); i++) {
            final Row copy = copied.get(i);
            if (identified) {
                insertRestored(copy, ids.get(i).longValue());
            } else {
                insert(copy);
            }
        }
    }

    /**
     * Fills this storage, which holds no row yet, with the rows another table's storage held at one moment, the row
     * objects themselves and their identities there: what a secondary database's table takes of its primary's at a
     * refresh. A stored row is never changed in place (see {@link #replaceRow}), so the two tables share each row
     * for good; only the lists that order them are this storage's own. The rows are in the table's declared carriers
     * and were judged against its keys where they were written, so neither is done again; nothing is stamped as a
     * write of this table's and no snapshot is scheduled.
     *
     * @param shared the rows, as wide as the table
     * @param ids    their identities, index-aligned
     */
    public void adopt(final List<Row> shared, final List<Long> ids) {
        if (shared.size() != ids.size()) {
            throw new IllegalArgumentException("Rows and identities differ in number");
        }
        writing();
        long highest = -1;
        synchronized (rows) {
            synchronized (rowIds) {
                trackedRows.addAll(shared);
                for (int i = 0; i < ids.size(); i++) {
                    final long id = ids.get(i).longValue();
                    trackedIds.addLong(id);
                    highest = Math.max(highest, id);
                }
            }
        }
        if (highest >= 0) {
            engine.advanceRowIdsPast(highest);
        }
        rebuildPrimaryKeyIndex();
        writes.incrementAndGet();
    }

    /**
     * Stores a restored row under the identity it had: a row's METADATA$ROW_ID is the same after a restart from a
     * snapshot as before it, as an immutable row id is on the account, and a stream's pending change still names it.
     *
     * @param written the row
     * @param id      its identity
     */
    public void insertRestored(final Row written, final long id) {
        engine.advanceRowIdsPast(id);
        insertAs(written, id, true);
    }

    /**
     * A restored history row's identity, kept as it was saved.
     *
     * @param id the identity it had
     * @return the same identity, which no row stored later takes
     */
    public long keptRowId(final long id) {
        StatementReadSet.note(this);
        engine.advanceRowIdsPast(id);
        return id;
    }

    private void insertAs(final Row written, final long id, final boolean judged) {
        writing();
        store(written, id, judged);
        written();
    }

    /** Puts a row after the others, under a new identity where {@code id} is negative. */
    private void store(final Row written, final long id, final boolean judged) {
        requireWidth(written);
        final Row row = sharing(inDeclaredCarriers(written));
        indexCurrentKey();
        if (judged) {
            requireNewKeys(row);
        }

        // The primary key's index is kept whether or not the engine enforces the key.
        final Object pk = primaryKeyOf(row);
        if (pk != null) {
            primaryKeyIndex.put(pk, rows.size());
        }

        rows.add(row);
        synchronized (rowIds) {
            trackedIds.addLong(id >= 0 ? id : engine.nextRowId());
        }
    }

    /** Refuses a row that is not as wide as the table (columnCount avoids the defensive copy getColumns() makes). */
    private void requireWidth(final Row row) {
        if (row.getValues().size() != metadata.columnCount()) {
            throw new RuntimeException("Row column count mismatch");
        }
    }

    /** The keys the table holds its rows to (see {@link EnforcedKey}). */
    private List<EnforcedKey> enforcedKeys() {
        return EnforcedKey.of(metadata, engine.enforcePrimaryKey, engine.enforceUniqueKey);
    }

    /** Refuses a new row that repeats a key a stored row holds. A UNIQUE key has no index and is looked for. */
    private void requireNewKeys(final Row row) {
        for (final EnforcedKey key : enforcedKeys()) {
            final List<Object> value = key.valueOf(row);
            if (value == null) {
                continue;
            }
            if (key.isPrimary()) {
                if (primaryKeyIndex.containsKey(primaryKeyOf(row))) {
                    throw key.repeatedBy(row);
                }
                continue;
            }
            for (final Row existing : rows) {
                if (value.equals(key.valueOf(existing))) {
                    throw key.repeatedBy(row);
                }
            }
        }
    }

    /**
     * Refuses the changes a COMMIT is about to write where the table cannot take them, before any is written: a row
     * of another width than the table's, and a key value a changed or an added row takes that another row of the
     * table holds once all of them are written. Another session may have committed that row since the transaction
     * looked. A key two rows shared before, and no written row takes, is none of the commit's.
     *
     * @param updates the new images of stored rows, by row identity, or null for none; a row no longer stored is
     *                passed over
     * @param deletes the identities of the rows deleted, or null for none
     * @param inserts the rows added, or null for none
     */
    public void requireApplicable(final Map<Long, Row> updates, final Set<Long> deletes, final List<Row> inserts) {
        if (inserts != null) {
            for (final Row row : inserts) {
                requireWidth(row);
            }
        }
        final List<EnforcedKey> keys = enforcedKeys();
        if (keys.isEmpty() || (updates == null || updates.isEmpty()) && (inserts == null || inserts.isEmpty())) {
            return;
        }
        final List<Row> before = new ArrayList<>();
        final List<Row> after = new ArrayList<>();
        final TableRowsState committed = rowsState();
        if (updates != null && !updates.isEmpty()) {
            for (int i = 0; i < committed.size(); i++) {
                final Row image = updates.get(Long.valueOf(committed.id(i)));
                if (image != null) {
                    before.add(committed.row(i));
                    after.add(image);
                }
            }
        }
        if (inserts != null) {
            for (final Row row : inserts) {
                before.add(null);
                after.add(row);
            }
        }
        for (final EnforcedKey key : keys) {
            final Set<List<Object>> taken = key.requireDistinct(before, after);
            if (key.isPrimary()) {
                for (final List<Object> value : taken) {
                    final long holder = rowIdOfPrimaryKey(value);
                    if (holder >= 0 && !isWritten(holder, updates, deletes)) {
                        throw key.repeatedBy(getRow(positionOf(holder, Integer.MAX_VALUE)));
                    }
                }
            } else if (!taken.isEmpty()) {
                for (int i = 0; i < committed.size(); i++) {
                    if (!isWritten(committed.id(i), updates, deletes)) {
                        key.requireNotTaken(taken, committed.row(i));
                    }
                }
            }
        }
    }

    private static boolean isWritten(final long id, final Map<Long, Row> updates, final Set<Long> deletes) {
        final Long identity = Long.valueOf(id);
        return updates != null && updates.containsKey(identity) || deletes != null && deletes.contains(identity);
    }

    /**
     * Writes a row's new image. The statement or the COMMIT that writes it has judged its keys with every other row it
     * writes, which row by row could not be told: two rows may swap theirs.
     *
     * @param rowIndex the row's position
     * @param written  its new image
     */
    public void update(final int rowIndex, final Row written) {
        writing();
        replace(rowIndex, written);
        written();
    }

    /**
     * Writes the new images of rows, one write of the table. Their keys are judged as {@link #update} says.
     *
     * @param indices the rows' positions
     * @param images  their new images, index-aligned
     */
    void updateAll(final List<Integer> indices, final List<Row> images) {
        if (indices.isEmpty()) {
            return;
        }
        writing();
        for (int i = 0; i < images.size(); i++) {
            replace(indices.get(i).intValue(), images.get(i));
        }
        written();
    }

    private void replace(final int rowIndex, final Row written) {
        if (rowIndex < 0 || rowIndex >= rows.size()) {
            throw new RuntimeException("Invalid row index: " + rowIndex);
        }
        final Row newRow = sharing(inDeclaredCarriers(written));
        indexCurrentKey();
        final Object oldPk = primaryKeyOf(rows.get(rowIndex));
        final Object newPk = primaryKeyOf(newRow);
        rows.set(rowIndex, newRow);
        if (newPk == null || !newPk.equals(oldPk)) {
            if (oldPk != null) {
                // A row written before this one may have taken the value over, which it then keeps.
                primaryKeyIndex.remove(oldPk, Integer.valueOf(rowIndex));
            }
            if (newPk != null) {
                primaryKeyIndex.put(newPk, Integer.valueOf(rowIndex));
            }
        }
    }

    /**
     * Takes back what a COMMIT wrote into the rows (see {@link AppliedRows}): the rows it added go, the ones it
     * deleted stand again where they stood under the identities they had, and the ones it replaced are as they were.
     *
     * @param applied what it wrote
     */
    void takeBack(final AppliedRows applied) {
        writing();
        synchronized (rows) {
            synchronized (rowIds) {
                final List<Integer> deletedAt = applied.deletedAt();
                final int kept = applied.rowsBefore() - deletedAt.size();
                final int first = deletedAt.isEmpty() ? kept : deletedAt.get(0).intValue();
                final List<Row> tailRows = new ArrayList<>(trackedRows.subList(first, kept));
                final List<Long> tailIds = new ArrayList<>(trackedIds.subList(first, kept));
                trackedRows.truncate(first);
                trackedIds.truncate(first);
                int back = 0;
                int tail = 0;
                for (int at = first; at < applied.rowsBefore(); at++) {
                    if (back < deletedAt.size() && deletedAt.get(back).intValue() == at) {
                        trackedRows.add(applied.deleted().get(back));
                        trackedIds.add(applied.deletedIds().get(back));
                        back++;
                    } else {
                        trackedRows.add(tailRows.get(tail));
                        trackedIds.add(tailIds.get(tail));
                        tail++;
                    }
                }
                for (int i = applied.replaced().size() - 1; i >= 0; i--) {
                    trackedRows.set(applied.replacedAt().get(i).intValue(), applied.replaced().get(i));
                }
            }
        }
        rebuildPrimaryKeyIndex();
        written();
        // The rows are the ones the last snapshot holds: none is due for what the commit wrote and took back.
        engine.forgetDirty(this);
    }

    /** What the rows are of. */
    public Table metadata() {
        return metadata;
    }

    public void delete(final int rowIndex) {
        writing();
        if (rowIndex < 0 || rowIndex >= rows.size()) {
            return; // Silently ignore out of bounds (may have been deleted already)
        }

        rows.remove(rowIndex);
        rowIds.remove(rowIndex);

        // Rebuild primary key index after deletion
        rebuildPrimaryKeyIndex();
        written();
    }

    /**
     * Delete every row at {@code indices} in ONE compaction pass over rows/rowIds with a
     * single primary-key index rebuild at the end — the per-row {@link #delete(int)} path pays
     * an O(n) shift per removal plus a full index rebuild each time. Out-of-range indices are
     * ignored, matching {@link #delete(int)}; duplicates are harmless.
     */
    public void deleteAll(final List<Integer> indices) {
        writing();
        if (indices.isEmpty()) {
            return;
        }
        final Set<Integer> toDelete = new HashSet<>(indices);
        int first = Integer.MAX_VALUE;
        for (final Integer index : toDelete) {
            if (index.intValue() >= 0 && index.intValue() < first) {
                first = index.intValue();
            }
        }
        if (first >= rows.size()) {
            return;
        }
        // The rows before the first one deleted stay where they are, so a snapshot shares them (see ChunkedList).
        final List<Row> keptRows = new ArrayList<>(rows.size() - first);
        final List<Long> keptIds = new ArrayList<>(rowIds.size() - first);
        for (int i = first; i < rows.size(); i++) {
            if (!toDelete.contains(Integer.valueOf(i))) {
                keptRows.add(rows.get(i));
                keptIds.add(rowIds.get(i));
            }
        }
        synchronized (rows) {
            synchronized (rowIds) {
                trackedRows.truncate(first);
                trackedRows.addAll(keptRows);
                trackedIds.truncate(first);
                trackedIds.addAll(keptIds);
            }
        }
        rebuildPrimaryKeyIndex();
        written();
    }

    /**
     * Where every row write begins: the count of writes moves before the rows do. A statement that reads the rows
     * without holding the engine's data keeps the count it found (see {@link StatementReadSet}); were the count to
     * move after the rows, it could read a changed row under a count that still stands and take the rows for whole.
     */
    private void writing() {
        writes.incrementAndGet();
    }

    /**
     * Where every row write ends: the table's last data change is stamped with the writing statement's instant, which
     * an autocommit still holds once its pin is gone, and its snapshot is scheduled.
     */
    private void written() {
        metadata.markDataChanged(StatementClock.commitInstant());
        engine.markDirty(this);
        writes.incrementAndGet();
    }

    /**
     * A number that stays while the table's rows do and moves with every write to them: a dynamic table that reads
     * the table keeps it to tell whether the rows changed since its last refresh, as the account tells by the
     * table's micro-partitions. It is drawn the first time it is asked for after a write, so a table written many
     * times between two asks moves once.
     *
     * @return the mark
     */
    public long writeMark() {
        // Noted ahead of the table's monitor: a request that comes to hold the data here waits for it holding nothing.
        StatementReadSet.note(this);
        return drawnWriteMark();
    }

    private synchronized long drawnWriteMark() {
        final long now = writes.get();
        if (now != markedWrites) {
            writeMark = SnapshotSequence.mark();
            markedWrites = now;
        }
        return writeMark;
    }

    /**
     * Puts back the mark a snapshot of the engine's state saved with the rows just restored (see {@link #writeMark}):
     * a dynamic table that read them before the restart finds them unchanged, until the next write moves it.
     *
     * @param mark the saved mark, or 0 where the snapshot saved none
     */
    public synchronized void restoreWriteMark(final long mark) {
        if (mark > 0) {
            SnapshotSequence.advancePast(mark);
            writeMark = mark;
            markedWrites = writes.get();
        }
    }

    /**
     * A statement begins to apply its changes to the table's rows: until {@link #endApply} the rows are part-way
     * between two states, and a statement that reads them without holding the engine's data must not keep what it
     * reads (see {@link StatementReadSet}).
     */
    public void beginApply() {
        applying = true;
    }

    /** The statement has applied its changes. */
    public void endApply() {
        applying = false;
    }

    /**
     * Whether a statement is applying its changes to the table's rows.
     *
     * @return true between {@link #beginApply} and {@link #endApply}
     */
    public boolean isApplying() {
        return applying;
    }

    /**
     * How many times the table's rows were written: a statement that read them compares the count to tell whether
     * they changed since (see {@link StatementReadSet}).
     *
     * @return the count
     */
    public long writeCount() {
        return writes.get();
    }

    /**
     * {@link #writeCount}, with the table noted as read by the statement running on this thread: what a fact kept
     * beside the rows elsewhere is kept by, so that a write after the count is one the statement learns of.
     *
     * @return the count
     */
    public long writeCountRead() {
        StatementReadSet.note(this);
        return writes.get();
    }

    /**
     * The least and the greatest value a column's stored rows hold, and whether one is NULL: drawn from every row the
     * first time it is asked for after a write, and kept until the next.
     *
     * @param column the column's position
     * @return the interval
     */
    public ValueRange columnRange(final int column) {
        StatementReadSet.note(this);
        final StoredColumnFact<ValueRange> held = columnRanges.get(Integer.valueOf(column));
        // Read first: a write that begins while the rows are read moves the count past it.
        final long count = writes.get();
        if (held != null && held.writeCount() == count) {
            return held.fact();
        }
        noteFactDrawn();
        final ColumnRangeFact reader = new ColumnRangeFact(column);
        final ValueRange range = engine.keepsChunkStatistics() ? chunkedFact("range\u0000" + column, reader)
            : readWhole(reader);
        if (writes.get() == count && !applying) {
            columnRanges.put(Integer.valueOf(column), new StoredColumnFact<>(count, range));
        }
        return range;
    }

    /** A fact read from every row the table holds, counted in {@link #factRowsRead}. */
    private <T> T readWhole(final ColumnFactReader<T> reader) {
        final List<Row> all = new ArrayList<>(rows);
        FACT_ROWS_READ.get()[0] += all.size();
        return reader.read(all);
    }

    /**
     * A fact put together from its parts, one of each chunk the rows stand in (see {@link ChunkedFactReader}): the
     * chunks are those of the rows as they stand, taken as a snapshot takes them, so every chunk no write touched
     * since the fact was last asked tells the part it told then and only the others' rows are read.
     */
    private <P, T> T chunkedFact(final String asked, final ChunkedFactReader<P, T> reader) {
        final ChunkedList<Row> taken;
        synchronized (rows) {
            lastTakenRows = ChunkedList.of(trackedRows, lastTakenRows, trackedRows.takeChangedFrom());
            taken = lastTakenRows;
        }
        final long[] read = FACT_ROWS_READ.get();
        final List<P> parts = new ArrayList<P>(taken.chunkCount());
        for (int chunk = 0; chunk < taken.chunkCount(); chunk++) {
            parts.add(taken.partOf(chunk, asked, reader, read));
        }
        return reader.whole(parts);
    }

    /**
     * The least and the greatest value a column's stored rows hold as they order, whatever its type: drawn and kept
     * as {@link #columnRange} is.
     *
     * @param column the column's position
     * @return the two values; none where a row holds a NULL or there is no row
     */
    public List<Object> columnBounds(final int column) {
        StatementReadSet.note(this);
        final StoredColumnFact<List<Object>> held = columnBounds.get(Integer.valueOf(column));
        final long count = writes.get();
        if (held != null && held.writeCount() == count) {
            return held.fact();
        }
        noteFactDrawn();
        final List<Object> bounds = boundsOf(new ArrayList<>(rows), column);
        if (writes.get() == count && !applying) {
            columnBounds.put(Integer.valueOf(column), new StoredColumnFact<>(count, bounds));
        }
        return bounds;
    }

    /**
     * What the stored rows say for a plan, read from every row the first time it is asked for after a write and
     * kept until the next, as {@link #columnRange} is: a statement that plans over an unchanged table finds what
     * the statement before it read. A fact read beside a write is answered and not kept, and a table that holds
     * {@link #FACTS_OF_A_COLUMN} facts for each of its columns and {@link #MAX_COLUMN_FACTS} more drops them all
     * before it keeps another. Kept with the rows, they go when the table does.
     *
     * @param asked  what is asked, the same text for the same question: the fact's kind, its column and whatever
     *               else its answer depends on beside the rows
     * @param reader reads the fact from the rows
     * @param <T>    the fact
     * @return the fact, which may be null
     */
    @SuppressWarnings("unchecked")
    public <T> T columnFact(final String asked, final ColumnFactReader<T> reader) {
        StatementReadSet.note(this);
        final StoredColumnFact<Object> held = columnFacts.get(asked);
        // Read first: a write that begins while the rows are read moves the count past it.
        final long count = writes.get();
        if (held != null && held.writeCount() == count) {
            return (T) held.fact();
        }
        noteFactDrawn();
        final T fact = reader instanceof ChunkedFactReader && engine.keepsChunkStatistics()
            ? chunkedFact(asked, (ChunkedFactReader<?, T>) reader) : readWhole(reader);
        if (writes.get() == count && !applying) {
            // Each column has a few facts of its own; the questions asked beside them are what has no end.
            if (columnFacts.size() >= MAX_COLUMN_FACTS + FACTS_OF_A_COLUMN * metadata.columnCount()) {
                columnFacts.clear();
            }
            columnFacts.put(asked, new StoredColumnFact<Object>(count, fact));
        }
        return fact;
    }

    /**
     * How many times the statements run by this thread have read a table's every row for a fact a plan asked of
     * them: once for each fact and state of the rows where {@link #columnFact} keeps it, and once for each asking
     * where the rows are a transaction's own view or a version read at a point, which is kept nowhere.
     *
     * @return the count
     */
    public static long factsDrawn() {
        return FACTS_DRAWN.get()[0];
    }

    /**
     * How many rows the statements run by this thread have read for the facts plans asked of stored rows: every row
     * of a table for a fact read whole, and the rows of the chunks written since for a fact its chunks tell their
     * parts of (see {@link ChunkedFactReader}).
     *
     * @return the count
     */
    public static long factRowsRead() {
        return FACT_ROWS_READ.get()[0];
    }

    // The readings of every row of a relation for a column's bounds (see boundsRead).
    private static final ThreadLocal<long[]> BOUNDS_READ = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    /** Counts one reading of a table's every row for a plan's fact (see {@link #factsDrawn}). */
    public static void noteFactDrawn() {
        FACTS_DRAWN.get()[0]++;
    }

    /**
     * The least and the greatest value rows hold in a column, as they order.
     *
     * @param rows   the rows
     * @param column the column's position
     * @return the two values; none where a row holds a NULL or there is no row
     */
    public static List<Object> boundsOf(final List<Row> rows, final int column) {
        final ChunkDescribed scan = rows instanceof ChunkDescribed ? (ChunkDescribed) rows : null;
        if (scan != null) {
            final List<Object> kept = scan.keptBounds(column);
            final List<Object> told = kept != null ? kept : boundsOfChunks(scan, column);
            if (told != null) {
                return told;
            }
        }
        final List<Object> read = boundsRead(rows, column);
        if (scan != null) {
            scan.keepBounds(column, read);
        }
        return read;
    }

    /**
     * How many times this thread read every row of a relation for a column's least and greatest value so far.
     *
     * @return the count
     */
    public static long boundsRead() {
        return BOUNDS_READ.get()[0];
    }

    private static List<Object> boundsRead(final List<Row> rows, final int column) {
        BOUNDS_READ.get()[0]++;
        Object least = null;
        Object greatest = null;
        for (final Row row : rows) {
            final Object value = column < row.size() ? row.getValue(column) : null;
            if (value == null) {
                return Collections.emptyList();
            }
            if (least == null || ValueComparisons.compareValues(value, least) < 0) {
                least = value;
            }
            if (greatest == null || ValueComparisons.compareValues(value, greatest) > 0) {
                greatest = value;
            }
        }
        return least == null ? Collections.emptyList() : Arrays.asList(least, greatest);
    }

    /**
     * {@link #boundsOf} of a scan's rows from the statistics of the chunks they stand in, where every chunk has
     * them and the column holds texts alone or exact numbers alone: the least of the chunks' least values and the
     * greatest of their greatest, each the first met of its value, as reading the rows one by one answers. No row
     * is read.
     *
     * @return the two values, none where a chunk holds a NULL or there is no row; null where the chunks cannot
     *         tell and the rows are to be read
     */
    private static List<Object> boundsOfChunks(final ChunkDescribed scan, final int column) {
        if (!scan.describes(column)) {
            return null;
        }
        ChunkValueKind kind = null;
        Object least = null;
        Object greatest = null;
        for (int chunk = 0; chunk < scan.chunks(); chunk++) {
            final ChunkBounds bounds = scan.bounds(chunk, column);
            if (bounds == null) {
                return null;
            }
            if (bounds.holdsNull()) {
                return Collections.emptyList();
            }
            if (bounds.kind() != ChunkValueKind.TEXT && bounds.kind() != ChunkValueKind.NUMBER
                    || kind != null && kind != bounds.kind()) {
                return null;
            }
            kind = bounds.kind();
            if (least == null || ValueComparisons.compareValues(bounds.least(), least) < 0) {
                least = bounds.least();
            }
            if (greatest == null || ValueComparisons.compareValues(bounds.greatest(), greatest) > 0) {
                greatest = bounds.greatest();
            }
        }
        return least == null ? Collections.emptyList() : Arrays.asList(least, greatest);
    }

    /**
     * The least and the greatest value rows hold in a column, and whether one is NULL.
     *
     * @param rows   the rows
     * @param column the column's position
     * @return the interval
     */
    public static ValueRange rangeOf(final List<Row> rows, final int column) {
        ValueRange range = ValueRange.EMPTY;
        boolean holdsNull = false;
        for (final Row row : rows) {
            final Object value = column < row.size() ? row.getValue(column) : null;
            holdsNull |= value == null;
            range = range.including(ValueRange.exactOf(value));
        }
        return range.withNullable(holdsNull);
    }

    public List<Row> scan() {
        StatementReadSet.note(this);
        return new ArrayList<>(rows);
    }

    /**
     * {@link #scan}, the rows knowing the statistics of the chunks they stand in: a filter on one of the columns
     * asks each chunk's least and greatest value before it reads the chunk's rows (see {@link ScannedRows}).
     *
     * <p>The chunks are those of the rows as they stand now, taken as a snapshot takes them: every chunk no write
     * touched since the list before is that list's chunk, with the statistics drawn from it, and the next snapshot
     * shares them in turn. No row is copied but into the reader's own list, as a scan always copied them.
     *
     * @param columns the positions of the columns to keep statistics of
     * @return the rows, the reader's own list
     */
    public List<Row> scanBounded(final int[] columns) {
        StatementReadSet.note(this);
        synchronized (rows) {
            lastTakenRows = ChunkedList.of(trackedRows, lastTakenRows, trackedRows.takeChangedFrom());
            return new ScannedRows(trackedRows).describedBy(lastTakenRows, lastTakenRows.size(), columns);
        }
    }

    /**
     * {@link #scanBounded} with, index-aligned, the rows' identities, taken together with them: what a statement that
     * writes some of the rows it reads knows them by.
     *
     * @param columns the positions of the columns to keep statistics of, or null for none
     * @param ids     receives each row's identity
     * @return the rows, the reader's own list
     */
    public List<Row> scanBoundedWithIds(final int[] columns, final List<Long> ids) {
        StatementReadSet.note(this);
        synchronized (rows) {
            ids.addAll(rowIds);
            return columns == null ? new ArrayList<>(rows) : scanBounded(columns);
        }
    }

    /**
     * The rows stored now and, index-aligned, their identities, taken together: what a snapshot of the engine's
     * state saves.
     *
     * @param ids receives each row's identity
     * @return the rows
     */
    public List<Row> scanWithIds(final List<Long> ids) {
        StatementReadSet.note(this);
        synchronized (rows) {
            ids.addAll(rowIds);
            return new ArrayList<>(rows);
        }
    }

    /** Install a REPLACEMENT row at {@code index} — UPDATE never mutates a stored row in place,
     *  which is what lets {@link #takeSnapshot} keep pointer copies instead of deep copies. */
    public void replaceRow(final int index, final Row newRow) {
        update(index, newRow);
    }

    /**
     * The row with every exact-numeric cell in the ONE carrier its column holds — a scale-0 column's
     * Long, a scaled column's BigDecimal at that scale (see {@link ExactValues}). Every write lands here
     * (INSERT, UPDATE, MERGE, CTAS, COPY, a clone), so a value written by any of them is the same class
     * as one written by any other. A VARIANT holding a folded FLOAT drops that origin (see
     * {@link FloatOriginNode#withoutOrigin}), and a VARIANT column holds a scaled NUMBER's number descaled, 2.5 out
     * of a NUMBER(10,3), as its cast to VARIANT does. The row is copied before a cell is replaced: a caller's row — a
     * result set's, a snapshot's — is never rewritten under it.
     */
    private Row inDeclaredCarriers(final Row row) {
        Row stored = row;
        final int count = Math.min(row.size(), metadata.columnCount());
        for (int i = 0; i < count; i++) {
            final Object value = row.getValue(i);
            final Object stripped = FloatOriginNode.withoutOrigin(value);
            if (stripped != value) {
                // A stored double has lost the folded FLOAT's origin: it reads back as any computed one.
                if (stored == row) {
                    stored = row.copy();
                }
                stored.setValue(i, stripped);
                continue;
            }
            if (!(value instanceof Number)) {
                continue;
            }
            final DataType type = metadata.columnAt(i).getDataType();
            final Object carrier;
            if (type instanceof VariantType) {
                final VariantValue variant = value instanceof BigDecimal
                    ? ScaledDecimalNode.variantOf((BigDecimal) value) : null;
                carrier = variant != null ? variant : value;
            } else if (!(type instanceof NumericType) || ExactValues.isCarrier(value, (NumericType) type)
                    || NumericType.isApproximate(type)) {
                continue;
            } else {
                carrier = ExactValues.written(value, (NumericType) type);
            }
            if (carrier != value) {
                if (stored == row) {
                    stored = row.copy();
                }
                stored.setValue(i, carrier);
            }
        }
        return stored;
    }

    /**
     * The row as it is stored where the engine shares cell values (see {@link SharedCells}): each plain cell holds
     * the object of an equal value the column was written lately. The row is copied before a cell is replaced.
     */
    private Row sharing(final Row row) {
        return engine.sharesCells() ? sharedCells.shared(row) : row;
    }

    /**
     * How many cells this table stored with the object of an equal value written before.
     *
     * @return the count; 0 where the engine does not share cell values
     */
    public long sharedCells() {
        return sharedCells.sharedCells();
    }

    /**
     * Removes a dropped column's slot from every stored row and from every retained time-travel
     * snapshot. Rows are positional, so a value left behind would surface under whichever column
     * later occupies its slot. History loses the slot too: a time-travel read answers through the
     * table's CURRENT columns (live-verified — {@code AT(STATEMENT => …)} after a DROP COLUMN answers
     * without the dropped column). Called once the catalog has dropped the column, so the row
     * identities, the order and every other value stay exactly as they were. Each snapshot keeps the
     * rows as it took them besides ({@link TableSnapshot#asTakenRows}), which a CLONE as of a point
     * before the drop reads, dropped column and all.
     *
     * @param index the dropped column's position before the drop
     */
    public void dropColumnSlot(final int index) {
        writing();
        // Snapshots share row objects with the live list and with one another, so each distinct row is
        // narrowed ONCE and every holder is handed the same replacement.
        final Map<Row, Row> narrowed = new IdentityHashMap<>();
        synchronized (rows) {
            for (int i = 0; i < rows.size(); i++) {
                rows.set(i, withoutSlot(rows.get(i), index, narrowed));
            }
        }
        for (int s = 0; s < snapshots.size(); s++) {
            final TableSnapshot snapshot = snapshots.get(s);
            final List<Row> kept = new ArrayList<>(snapshot.rows.size());
            for (final Row row : snapshot.rows) {
                kept.add(withoutSlot(row, index, narrowed));
            }
            snapshots.set(s, new TableSnapshot(snapshot.epochMillis, snapshot.sequence, kept, snapshot.rowIds,
                snapshot.layout, snapshot.asTakenRows));
        }
        rebuildPrimaryKeyIndex();
    }

    /**
     * Appends a newly added column's slot to every stored row and to every retained time-travel snapshot,
     * holding the value the column takes where a row has none of its own — its default, or NULL. History
     * gains the slot too: a time-travel read answers through the table's CURRENT columns, and a row read
     * from before the ADD shows the new column's default (live-verified). Called once the catalog has
     * added the column, as its last one. Each snapshot keeps the rows as it took them besides, without the
     * column, which a CLONE as of a point before the add reads.
     *
     * @param value the value the new column takes in the rows that already exist
     * @return the value as the column stores it, in its declared carrier
     */
    public Object appendColumnSlot(final Object value) {
        writing();
        final Object stored = carrierFor(value, metadata.columnCount() - 1);
        final Map<Row, Row> widened = new IdentityHashMap<>();
        final boolean hadRows;
        synchronized (rows) {
            hadRows = !rows.isEmpty();
            for (int i = 0; i < rows.size(); i++) {
                rows.set(i, withSlotAppended(rows.get(i), stored, widened));
            }
        }
        for (int s = 0; s < snapshots.size(); s++) {
            final TableSnapshot snapshot = snapshots.get(s);
            final List<Row> kept = new ArrayList<>(snapshot.rows.size());
            for (final Row row : snapshot.rows) {
                kept.add(withSlotAppended(row, stored, widened));
            }
            snapshots.set(s, new TableSnapshot(snapshot.epochMillis, snapshot.sequence, kept, snapshot.rowIds,
                snapshot.layout, snapshot.asTakenRows));
        }
        if (hadRows) {
            written();
        }
        return stored;
    }

    /** One value in the carrier the column at {@code index} holds, as every write path stores it. */
    private Object carrierFor(final Object value, final int index) {
        if (!(value instanceof Number) || index < 0 || index >= metadata.columnCount()) {
            return value;
        }
        final DataType type = metadata.columnAt(index).getDataType();
        if (type instanceof VariantType && value instanceof BigDecimal) {
            final VariantValue variant = ScaledDecimalNode.variantOf((BigDecimal) value);
            return variant != null ? variant : value;
        }
        if (!(type instanceof NumericType) || ExactValues.isCarrier(value, (NumericType) type)
                || NumericType.isApproximate(type)) {
            return value;
        }
        return ExactValues.written(value, (NumericType) type);
    }

    /** The row with {@code value} appended; only a row exactly one slot short of the table takes it. */
    private Row withSlotAppended(final Row row, final Object value, final Map<Row, Row> widened) {
        if (row.size() != metadata.columnCount() - 1) {
            return row;
        }
        final Row done = widened.get(row);
        if (done != null) {
            return done;
        }
        final List<Object> values = new ArrayList<>(row.getValues());
        values.add(value);
        final Row replacement = Row.of(values);
        widened.put(row, replacement);
        return replacement;
    }

    /** The row without the value at {@code index}; a row too short to hold that slot is kept as it is. */
    private static Row withoutSlot(final Row row, final int index, final Map<Row, Row> narrowed) {
        if (index >= row.size()) {
            return row;
        }
        final Row done = narrowed.get(row);
        if (done != null) {
            return done;
        }
        final List<Object> values = new ArrayList<>(row.getValues());
        values.remove(index);
        final Row replacement = Row.of(values);
        narrowed.put(row, replacement);
        return replacement;
    }

    /** The live row at {@code index} (used at deferred-apply time to capture pre-change values). */
    public Row getRow(final int index) {
        StatementReadSet.note(this);
        return rows.get(index);
    }

    /**
     * The identity of the row that holds a value of the primary key.
     *
     * @param value the value, as {@link EnforcedKey#valueOf} answers it
     * @return the row's identity, or -1 when no stored row holds the value
     */
    public long rowIdOfPrimaryKey(final List<Object> value) {
        StatementReadSet.note(this);
        if (!indexedKey.equals(metadata.getPrimaryKeys())) {
            // The key changed and no row was written since: a read leaves the index to the next write.
            for (int i = 0; i < rows.size(); i++) {
                if (indexKey(value).equals(primaryKeyOf(rows.get(i)))) {
                    return getRowId(i);
                }
            }
            return -1L;
        }
        final Integer index = primaryKeyIndex.get(indexKey(value));
        synchronized (rowIds) {
            // Read beside another session's write, the index may name a place that is gone: the count of writes tells.
            return index != null && index.intValue() < trackedIds.size() ? trackedIds.getLong(index.intValue()) : -1L;
        }
    }

    /** The value of the primary key a row holds, as the index keys it; null without a key and where one is NULL. */
    private Object primaryKeyOf(final Row row) {
        if (!metadata.hasPrimaryKeyColumns()) {
            return null;
        }
        final List<Object> value = HybridKeys.keyOf(metadata, metadata.getPrimaryKeys(), row);
        return value == null ? null : indexKey(value);
    }

    /** A key of one column by its value alone, one of several by the list. */
    private static Object indexKey(final List<Object> value) {
        return value.size() == 1 ? value.get(0) : value;
    }

    public int getRowCount() {
        StatementReadSet.note(this);
        return rows.size();
    }

    /**
     * How many rows the table holds this instant, read holding nothing: for a count that is put on record once a
     * statement is done - the rows its tables hold then - and that no statement computes with. Read between two
     * statements it would otherwise take the data, and wait behind every statement that applies its changes, for
     * a number another session's statement may move the moment after.
     *
     * @return the count as it stands
     */
    public int rowCountNow() {
        return rows.size();
    }

    /**
     * The name of the table these rows are, as a refusal names it.
     *
     * @return the table's name
     */
    public String tableName() {
        return metadata.getName();
    }

    /**
     * Whether the table holds a row right now, asked for what a statement records about itself rather than for what
     * it computes: the answer is not part of what the statement read (see {@link StatementReadSet}), so another
     * session's write to the table does not make the statement stale.
     *
     * @return true when at least one row is stored
     */
    public boolean holdsRowsNow() {
        return !rows.isEmpty();
    }

    /** Stable identity of the row currently at {@code index} (index-aligned with {@link #scan()}). */
    public long getRowId(final int index) {
        StatementReadSet.note(this);
        synchronized (rowIds) {
            return trackedIds.getLong(index);
        }
    }

    /**
     * Where the row of an identity stands now.
     *
     * @param id    the row's identity
     * @param hinted where it stood when it was written: rows deleted before it since have moved it towards the start,
     *              so it is looked for from there back first
     * @return its position, or -1 when the table no longer holds it
     */
    public int positionOf(final long id, final int hinted) {
        synchronized (rowIds) {
            final int from = Math.min(hinted, trackedIds.size() - 1);
            for (int i = from; i >= 0; i--) {
                if (trackedIds.getLong(i) == id) {
                    return i;
                }
            }
            for (int i = from + 1; i < trackedIds.size(); i++) {
                if (trackedIds.getLong(i) == id) {
                    return i;
                }
            }
            return -1;
        }
    }

    /** TableSnapshot of the stable row ids, index-aligned with {@link #scan()}. */
    public List<Long> getRowIds() {
        StatementReadSet.note(this);
        return new ArrayList<>(rowIds);
    }

    public void clear() {
        writing();
        rows.clear();
        rowIds.clear();
        primaryKeyIndex.clear();
        written();
    }

    /** The next IDENTITY/AUTOINCREMENT value. The sequence is the table's own; see {@link Table#drawIdentityValue}. */
    public long getNextAutoIncrementValue() {
        return metadata.drawIdentityValue();
    }

    /** Rebuilds the index where the primary key is not the one it was built for: one added, dropped or renamed. */
    private void indexCurrentKey() {
        if (metadata.hasPrimaryKeyColumns() ? !indexedKey.equals(metadata.getPrimaryKeys()) : !indexedKey.isEmpty()) {
            rebuildPrimaryKeyIndex();
        }
    }

    private void rebuildPrimaryKeyIndex() {
        primaryKeyIndex.clear();
        indexedKey = metadata.getPrimaryKeys();
        if (indexedKey.isEmpty()) {
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            final Object pk = primaryKeyOf(rows.get(i));
            if (pk != null) {
                primaryKeyIndex.put(pk, i);
            }
        }
    }
}
