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

package dev.frostlake.transaction;

import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamVersion;
import dev.frostlake.metastore.model.StreamVersionKind;
import dev.frostlake.storage.AppliedRows;
import dev.frostlake.storage.ColumnFactReader;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.SnapshotSequence;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.stream.StreamManager;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-transaction buffer of pending changes — the foundation of the deferred-apply / READ COMMITTED model.
 * Instead of mutating live storage, DML records changes here:
 *
 * <ul>
 *   <li>{@link #overlayRows} gives the transaction its OWN view — committed base rows with this write
 *       set's updates applied, deletes removed, and inserts appended. So own writes are visible to self,
 *       while other transactions' uncommitted writes are not (they live in their own write set, never in
 *       the shared base store until commit) — exactly READ COMMITTED.</li>
 *   <li>{@link #applyTo} flushes the buffer to the base store on COMMIT; simply discarding the write set
 *       (never calling {@code applyTo}) IS the ROLLBACK.</li>
 * </ul>
 *
 * Existing base rows are referenced by their STABLE id ({@link TableStorage#getRowId}), never by position,
 * so an interleaving mutation can't make the buffer target the wrong row.
 *
 * <p>The DML executors write here under deferred apply, the default. Modifying a row this same transaction just
 * inserted (its id is not a base id) is handled by the executor mutating the pending insert directly, not here.
 */
public class TransactionWriteSet {

    /** table → rows inserted by this transaction (not yet in the base store). */
    private final Map<String, List<Row>> inserts = new LinkedHashMap<>();
    /** table → (stable base-row id → new value) for base rows updated by this transaction. */
    private final Map<String, Map<Long, Row>> updates = new LinkedHashMap<>();
    /** table → stable ids of base rows deleted by this transaction. */
    private final Map<String, Set<Long>> deletes = new LinkedHashMap<>();

    /**
     * What each statement did to each table it changed or named, by statement ordinal and table, in the order the
     * statements first did so: the versions a COMMIT writes, one for each (see StatementTableChange).
     */
    private Map<String, StatementTableChange> statementChanges = new LinkedHashMap<>();
    /** The change found last, which a statement writing many rows of one table finds again at once. */
    private StatementTableChange lastChange;
    /** table → the PARTITIONS lock its writes took (SHOW LOCKS' rows). */
    private final Map<String, TableLock> tableLocks = new LinkedHashMap<>();
    /** Raw (as-passed) table spellings the running statement has written — see {@link #recordTableWrite}. */
    private final Set<String> lockNotedRaw = new HashSet<>();

    /**
     * Every table the transaction has noted anything for, upper-cased, and never fewer: what another session's
     * statement asks before it looks at anything else of this transaction. A statement that moves or reshapes a
     * table follows it in the transactions that hold it, which stand still under what that statement holds; a
     * transaction that does not hold the table may be writing its own changes at that moment, and is left alone.
     */
    private final Set<String> concerned = ConcurrentHashMap.newKeySet();
    /** The query ID of the statement {@link #lockNotedRaw} was noted for. */
    private String lockNotedWriter;

    // Copy-on-first-mutation statement savepoint: while one is active, each mutator snapshots a
    // table's three entries the FIRST time the statement touches that table — the former full
    // copy() paid O(all pending rows) per statement however few tables the statement touched.
    private WriteSetSavepoint activeSavepoint;

    /** The savepoints of the statements that are running a statement of their own, outermost first. */
    private final ArrayDeque<WriteSetSavepoint> enclosing = new ArrayDeque<>();

    /** How many completed statements' savepoints are kept at most, the same window a table's history keeps. */
    private static final int MAX_KEPT_STATEMENTS = 200;

    /** How many rows and row ids the kept savepoints may hold between them. */
    private static final long MAX_KEPT_ENTRIES = 1_000_000L;

    /**
     * The savepoints of the statements that completed and changed something, oldest first: each holds the tables
     * its statement changed as they stood before it.
     */
    private final ArrayDeque<WriteSetSavepoint> completed = new ArrayDeque<>();
    private long keptEntries;

    /** The ordinal of the statement begun last, from 1. */
    private long statementOrdinal;

    /** The tables written since {@link #takeWrittenTables} last asked: what one statement wrote. */
    private final Set<String> writtenTables = new LinkedHashSet<>();

    /** The newest ordinal whose savepoint was let go: a point that needs one at or below it cannot be read. */
    private long lastForgotten;

    /**
     * For a statement that ran statements with savepoints of their own, the ordinal of the last of them: the
     * statement's changes are everything up to that one, so a read of the transaction as the statement left it
     * looks past it.
     */
    private final TreeMap<Long, Long> lastRunBy = new TreeMap<>();

    /**
     * How many times the pending rows were changed: every method that changes what {@link #inserts},
     * {@link #updates} or {@link #deletes} hold counts one first (see {@link #viewChanged}), so a view read at one
     * count is the view for as long as the count stands.
     */
    private long viewChanges;

    /** What this transaction's view of a table said for a plan, by the table and what was asked (see viewFact). */
    private final Map<String, WriteSetViewFact> viewFacts = new HashMap<>();

    /** The most facts {@link #viewFact} keeps before it starts afresh. */
    private static final int MAX_VIEW_FACTS = 512;

    /**
     * Begin a statement savepoint (deferred-apply explicit transactions). A statement that begins one while
     * another's is running — a statement of a block, of a procedure's body, one a handler issues — is a statement
     * of its own: it alone is undone when it fails, and the statement that runs it undoes nothing afterwards.
     */
    public synchronized WriteSetSavepoint beginStatementSavepoint() {
        if (activeSavepoint != null) {
            activeSavepoint.markSuperseded();
            enclosing.addLast(activeSavepoint);
        }
        activeSavepoint = new WriteSetSavepoint(new LinkedHashMap<>(tableLocks), ++statementOrdinal);
        return activeSavepoint;
    }

    /**
     * End a statement's savepoint without restoring (the statement succeeded).
     *
     * @param savepoint what {@link #beginStatementSavepoint} returned for the statement
     */
    public synchronized void endStatementSavepoint(final WriteSetSavepoint savepoint) {
        if (!unwindTo(savepoint)) {
            return;
        }
        noteLastRunBy(savepoint);
        if (!activeSavepoint.touchedTables().isEmpty()) {
            completed.addLast(activeSavepoint);
            keptEntries += activeSavepoint.heldEntries();
            while (completed.size() > MAX_KEPT_STATEMENTS || keptEntries > MAX_KEPT_ENTRIES && completed.size() > 1) {
                final WriteSetSavepoint oldest = completed.removeFirst();
                keptEntries -= oldest.heldEntries();
                lastForgotten = oldest.ordinal();
                lastRunBy.headMap(Long.valueOf(lastForgotten), true).clear();
            }
        }
        activeSavepoint = enclosing.pollLast();
    }

    /** Notes the last statement a statement ran with a savepoint of its own, when it ran any. */
    private void noteLastRunBy(final WriteSetSavepoint savepoint) {
        if (statementOrdinal > savepoint.ordinal()) {
            lastRunBy.put(Long.valueOf(savepoint.ordinal()), Long.valueOf(statementOrdinal));
        }
    }

    /**
     * Makes a running statement's savepoint the active one again, letting go of the savepoints of the statements
     * it was running that never ended theirs: a failure it let out passed them by.
     *
     * @return false when the savepoint is no running statement's in this transaction, and nothing of it is left
     */
    private boolean unwindTo(final WriteSetSavepoint savepoint) {
        if (savepoint == null) {
            return false;
        }
        if (savepoint == activeSavepoint) {
            return true;
        }
        if (!enclosing.contains(savepoint)) {
            return false;
        }
        while (enclosing.peekLast() != savepoint) {
            enclosing.removeLast();
        }
        activeSavepoint = enclosing.removeLast();
        return true;
    }

    /**
     * The ordinal of the statement running now among the transaction's statements.
     *
     * @return the ordinal, from 1, or -1 when the statement runs under no savepoint
     */
    public synchronized long activeOrdinal() {
        return activeSavepoint == null ? -1L : activeSavepoint.ordinal();
    }

    /**
     * This transaction's view of {@code table} as it stood at one of the transaction's own statements: with every
     * change the transaction made up to and including that statement, or — for {@code before} — up to it and
     * without it. The view is the committed base under the pending changes of that moment, which the first later
     * statement to change the table kept as its pre-image; when none did, the table stands now as it stood then.
     *
     * @param table   the table's fully qualified name
     * @param base    the table's committed rows
     * @param ordinal the statement's ordinal, from {@link #activeOrdinal} as it ran
     * @param before  whether the view leaves the statement's own changes out
     * @return the rows, or null when the savepoints the point needs are no longer kept
     */
    public synchronized List<Row> overlayRowsAsOf(final String table, final TableStorage base, final long ordinal,
                                     final boolean before) {
        // What the statement changed includes what the statements it ran changed.
        final Long last = lastRunBy.get(Long.valueOf(ordinal));
        final long firstAfter = before ? ordinal : (last == null ? ordinal : last.longValue()) + 1;
        if (firstAfter <= lastForgotten) {
            return null;
        }
        for (final WriteSetSavepoint later : completed) {
            if (later.ordinal() >= firstAfter && later.isTouched(table)) {
                return overlay(base, later.insertsBefore(table), later.updatesBefore(table),
                    later.deletesBefore(table));
            }
        }
        if (activeSavepoint != null && activeSavepoint.ordinal() >= firstAfter && activeSavepoint.isTouched(table)) {
            return overlay(base, activeSavepoint.insertsBefore(table), activeSavepoint.updatesBefore(table),
                activeSavepoint.deletesBefore(table));
        }
        return overlayRows(table, base);
    }

    /**
     * Restore exactly the entries the failed statement touched, and the lock map. A statement that ran statements
     * of its own restores nothing: each of those undid itself or stands.
     *
     * @param savepoint what {@link #beginStatementSavepoint} returned for the statement
     * @return whether the statement's own changes were undone
     */
    public synchronized boolean rollbackToSavepoint(final WriteSetSavepoint savepoint) {
        viewChanged();
        if (!unwindTo(savepoint)) {
            return false;
        }
        noteLastRunBy(savepoint);
        if (savepoint.isSuperseded()) {
            activeSavepoint = enclosing.pollLast();
            return false;
        }
        final Map<String, StatementTableChange> kept = new LinkedHashMap<>();
        for (final Map.Entry<String, StatementTableChange> change : statementChanges.entrySet()) {
            if (change.getValue().getOrdinal() < savepoint.ordinal()) {
                kept.put(change.getKey(), change.getValue());
            }
        }
        statementChanges = kept;
        lastChange = null;
        for (final String table : savepoint.touchedTables()) {
            final List<Row> insertsPre = savepoint.insertsBefore(table);
            if (insertsPre == null) {
                inserts.remove(table);
            } else {
                inserts.put(table, insertsPre);
            }
            final Map<Long, Row> updatesPre = savepoint.updatesBefore(table);
            if (updatesPre == null) {
                updates.remove(table);
            } else {
                updates.put(table, updatesPre);
            }
            final Set<Long> deletesPre = savepoint.deletesBefore(table);
            if (deletesPre == null) {
                deletes.remove(table);
            } else {
                deletes.put(table, deletesPre);
            }
        }
        tableLocks.clear();
        tableLocks.putAll(savepoint.locksBefore());
        lockNotedRaw.clear();
        activeSavepoint = enclosing.pollLast();
        return true;
    }

    private void snapshotForSavepoint(final String table) {
        viewChanged();
        writtenTables.add(table);
        if (activeSavepoint == null || activeSavepoint.isTouched(table)) {
            return;
        }
        final List<Row> ins = inserts.get(table);
        final Map<Long, Row> upd = updates.get(table);
        final Set<Long> del = deletes.get(table);
        activeSavepoint.rememberTable(table,
            ins == null ? null : new ArrayList<>(ins),
            upd == null ? null : new LinkedHashMap<>(upd),
            del == null ? null : new HashSet<>(del));
    }

    public synchronized void recordInsert(final String table, final Row row) {
        recordInsert(table, row, true);
    }

    /**
     * Record a row an INSERT adds to a table.
     *
     * @param table      the table, fully qualified
     * @param row        the row
     * @param locksTable whether the INSERT takes the table's lock: it does where the table holds committed rows, and
     *                   takes none on an empty one (live-verified)
     */
    public synchronized void recordInsert(final String table, final Row row, final boolean locksTable) {
        snapshotForSavepoint(table);
        List<Row> list = inserts.get(table);
        if (list == null) {
            list = new ArrayList<>();
            inserts.put(table, list);
        }
        list.add(row);
        statementChange(table).addInserted();
        if (locksTable) {
            recordTableWrite(table);
        }
    }

    /** Record a new value for an existing base row (by stable id). No-op if this txn already deleted it. */
    public synchronized void recordUpdate(final String table, final long rowId, final Row newValue) {
        snapshotForSavepoint(table);
        final Set<Long> del = deletes.get(table);
        if (del != null && del.contains(rowId)) {
            return;
        }
        Map<Long, Row> map = updates.get(table);
        if (map == null) {
            map = new LinkedHashMap<>();
            updates.put(table, map);
        }
        map.put(rowId, newValue);
        statementChange(table).addUpdated();
        recordTableWrite(table);
    }

    /** Record deletion of an existing base row (by stable id); supersedes any pending update of that row. */
    public synchronized void recordDelete(final String table, final long rowId) {
        snapshotForSavepoint(table);
        final Map<Long, Row> upd = updates.get(table);
        if (upd != null) {
            upd.remove(rowId);
        }
        Set<Long> set = deletes.get(table);
        if (set == null) {
            set = new HashSet<>();
            deletes.put(table, set);
        }
        if (set.add(rowId)) {
            statementChange(table).addDeleted();
        }
        recordTableWrite(table);
    }

    /**
     * The transaction notes something for a table.
     *
     * @param table the table, fully qualified
     */
    void concern(final String table) {
        concerned.add(table.toUpperCase(Locale.ROOT));
    }

    /**
     * Whether the transaction has noted anything for a table. Safe to ask from another session's thread.
     *
     * @param table the table, fully qualified
     * @return false when the transaction holds nothing of the table
     */
    boolean concerns(final String table) {
        return concerned.contains(table.toUpperCase(Locale.ROOT));
    }

    /**
     * The change the running statement makes to a table, begun at its first change or note of the table.
     *
     * @param table the table, fully qualified
     * @return the change
     */
    private StatementTableChange statementChange(final String table) {
        final long ordinal = activeOrdinal();
        if (lastChange != null && lastChange.getOrdinal() == ordinal && lastChange.getTable().equals(table)) {
            return lastChange;
        }
        concern(table);
        final String key = ordinal + ":" + table;
        StatementTableChange change = statementChanges.get(key);
        if (change == null) {
            change = new StatementTableChange(ordinal, table, StatementClock.hostLocal());
            statementChanges.put(key, change);
        }
        lastChange = change;
        return change;
    }

    /**
     * Note the running statement as a DML statement of one kind writing a table, whether or not it changes a row: a
     * stream's backlog lists a version for each such statement (see StatementTableChange).
     *
     * @param table the table, fully qualified
     * @param kind  INSERT, UPDATE, DELETE or MERGE
     */
    public synchronized void noteStatementTarget(final String table, final StreamVersionKind kind) {
        noteStatementTarget(table, kind, false);
    }

    /**
     * The same, for a statement that rewrote the table whether or not it changed a row (see StatementTableChange).
     *
     * @param table     the table, fully qualified
     * @param kind      INSERT, UPDATE, DELETE or MERGE
     * @param rewritten whether the statement rewrote the table though it may have changed no row
     */
    public synchronized void noteStatementTarget(final String table, final StreamVersionKind kind, final boolean rewritten) {
        final StatementTableChange change = statementChange(table);
        change.noteKind(kind);
        if (rewritten) {
            change.noteRewritten();
        }
    }

    /**
     * Register the PARTITIONS lock a write of a row takes on a table — an INSERT's too (live-verified): acquired at
     * the table's first write, and named by the latest statement that changed a row of it. A lock entry is replaced,
     * never changed, so a statement's savepoint keeps the one it began with. The raw-spelling memo skips the
     * per-row upper-casing after a spelling's first write in a statement; it is cleared wherever lock entries can be
     * removed (statement rollback, {@link #clear}), since a memo entry must never outlive its lock.
     */
    private void recordTableWrite(final String table) {
        final String writer = StatementCancellation.runningQueryId();
        if (!Objects.equals(writer, lockNotedWriter)) {
            lockNotedRaw.clear();
            lockNotedWriter = writer;
        }
        if (!lockNotedRaw.add(table)) {
            return;
        }
        final String key = table.toUpperCase(Locale.ROOT);
        concerned.add(key);
        final TableLock held = tableLocks.get(key);
        if (held == null) {
            tableLocks.put(key, new TableLock(System.currentTimeMillis(), writer != null ? writer
                : UUID.randomUUID().toString()));
        } else if (writer != null && !writer.equals(held.getQueryId())) {
            tableLocks.put(key, new TableLock(held.getAcquiredOn(), writer));
        }
    }

    /** The tables this write set wrote, each with the lock its first write acquired. */
    public synchronized Map<String, TableLock> getTableLocks() {
        // A copy: another session's statement reads it (SHOW LOCKS) while the transaction writes on.
        return new LinkedHashMap<>(tableLocks);
    }

    /**
     * Record a TRUNCATE of {@code table} within this transaction: every committed base row (given by
     * {@code committedRowIds}) becomes a pending delete and any not-yet-committed inserts/updates for the
     * table are dropped. The transaction then sees the table as empty, while a rollback still restores the
     * committed rows — the base store is cleared only when these deletes are applied at commit. Clearing
     * the base store directly instead would let this transaction's buffered inserts reappear on next read.
     */
    public synchronized void recordTruncate(final String table, final List<Long> committedRowIds) {
        snapshotForSavepoint(table);
        statementChange(table).addTruncated(committedRowIds.size() + rowDelta(table));
        inserts.remove(table);
        updates.remove(table);
        deletes.put(table, new HashSet<>(committedRowIds));
        recordTableWrite(table);
    }

    /**
     * Discard every pending change (inserts, updates, deletes) for {@code table} — used when the table is
     * dropped or replaced within this transaction. The table (and its rows) will not exist after commit, so
     * flushing these buffered writes would fail against missing storage; dropping them here also stops a
     * drop-then-recreate of the same name in one transaction from resurrecting the pre-drop rows.
     */
    public synchronized void forgetTable(final String table) {
        viewChanged();
        viewFacts.clear();
        inserts.remove(table);
        updates.remove(table);
        deletes.remove(table);
        final Map<String, StatementTableChange> kept = new LinkedHashMap<>();
        for (final Map.Entry<String, StatementTableChange> change : statementChanges.entrySet()) {
            if (!change.getValue().getTable().equals(table)) {
                kept.put(change.getKey(), change.getValue());
            }
        }
        statementChanges = kept;
        lastChange = null;
    }

    /**
     * Removes a dropped column's slot from the rows this transaction buffered for {@code table}, so a
     * later COMMIT writes rows as wide as the table has become. The table is matched in any letter case,
     * as its lock entry is.
     *
     * @param table the table whose column was dropped, fully qualified
     * @param index the dropped column's position before the drop
     */
    public synchronized void dropColumnSlot(final String table, final int index) {
        viewChanged();
        for (final Map.Entry<String, List<Row>> pending : inserts.entrySet()) {
            if (!pending.getKey().equalsIgnoreCase(table)) {
                continue;
            }
            final List<Row> rows = pending.getValue();
            for (int i = 0; i < rows.size(); i++) {
                rows.set(i, withoutSlot(rows.get(i), index));
            }
        }
        for (final Map.Entry<String, Map<Long, Row>> pending : updates.entrySet()) {
            if (!pending.getKey().equalsIgnoreCase(table)) {
                continue;
            }
            for (final Map.Entry<Long, Row> update : pending.getValue().entrySet()) {
                update.setValue(withoutSlot(update.getValue(), index));
            }
        }
    }

    /**
     * Appends a newly added column's value to the rows this transaction buffered for {@code table} while
     * they were one slot narrower, so a later COMMIT writes rows as wide as the table has become.
     *
     * @param table the table the column was added to, fully qualified
     * @param width the table's column count after the add
     * @param value the value the new column takes in rows that already exist
     */
    public synchronized void appendColumnSlot(final String table, final int width, final Object value) {
        viewChanged();
        for (final Map.Entry<String, List<Row>> pending : inserts.entrySet()) {
            if (!pending.getKey().equalsIgnoreCase(table)) {
                continue;
            }
            final List<Row> rows = pending.getValue();
            for (int i = 0; i < rows.size(); i++) {
                rows.set(i, withSlotAppended(rows.get(i), width, value));
            }
        }
        for (final Map.Entry<String, Map<Long, Row>> pending : updates.entrySet()) {
            if (!pending.getKey().equalsIgnoreCase(table)) {
                continue;
            }
            for (final Map.Entry<Long, Row> update : pending.getValue().entrySet()) {
                update.setValue(withSlotAppended(update.getValue(), width, value));
            }
        }
    }

    /** The row with {@code value} appended when it is exactly one slot short of {@code width}. */
    private static Row withSlotAppended(final Row row, final int width, final Object value) {
        if (row == null || row.size() != width - 1) {
            return row;
        }
        final List<Object> values = new ArrayList<>(row.getValues());
        values.add(value);
        return Row.of(values);
    }

    /** The row without the value at {@code index}; a row too short to hold that slot is kept as it is. */
    private static Row withoutSlot(final Row row, final int index) {
        if (row == null || index >= row.size()) {
            return row;
        }
        final List<Object> values = new ArrayList<>(row.getValues());
        values.remove(index);
        return Row.of(values);
    }

    /** True if this transaction has deleted the base row with the given stable id. */
    public synchronized boolean isDeleted(final String table, final long rowId) {
        final Set<Long> del = deletes.get(table);
        return del != null && del.contains(rowId);
    }

    /** The pending new value for the base row with this stable id, or null if it isn't updated here. */
    public synchronized Row pendingUpdate(final String table, final long rowId) {
        final Map<Long, Row> upd = updates.get(table);
        return upd == null ? null : upd.get(rowId);
    }

    /** A snapshot of the rows this transaction has inserted into {@code table} (empty if none); the indices
     *  line up with {@link #setPendingInsert}/{@link #removePendingInsert}. */
    public synchronized List<Row> pendingInserts(final String table) {
        final List<Row> ins = inserts.get(table);
        return ins == null ? Collections.<Row>emptyList() : new ArrayList<>(ins);
    }

    /**
     * Every row this transaction has written into {@code table} as it stands: the new images of the rows it updated
     * and the rows it inserted.
     *
     * @param table the table's stored name
     * @return the rows
     */
    public synchronized List<Row> writtenRows(final String table) {
        final Map<Long, Row> upd = updates.get(table);
        final List<Row> written = upd == null ? new ArrayList<>() : new ArrayList<>(upd.values());
        written.addAll(pendingInserts(table));
        return written;
    }

    /** Whether this transaction gives {@code table} a row or a row's new image. */
    synchronized boolean writesRows(final String table) {
        final List<Row> ins = inserts.get(table);
        final Map<Long, Row> upd = updates.get(table);
        return ins != null && !ins.isEmpty() || upd != null && !upd.isEmpty();
    }

    /** Whether this transaction deletes a committed row of {@code table} or gives it a new image. */
    public synchronized boolean replacesRows(final String table) {
        final Map<Long, Row> upd = updates.get(table);
        final Set<Long> del = deletes.get(table);
        return upd != null && !upd.isEmpty() || del != null && !del.isEmpty();
    }

    /**
     * Every row a COMMIT changes in {@code table}: its committed row beside its new image, null for a row it adds and
     * for one it deletes. A change of a row no longer stored is passed over, as the COMMIT passes it over.
     *
     * @param table  the table's stored name
     * @param base   the table's committed rows
     * @param before takes the committed rows
     * @param after  takes the images, in the same order
     */
    synchronized void changedRows(final String table, final TableStorage base, final List<Row> before,
                                  final List<Row> after) {
        if (replacesRows(table)) {
            final Map<Long, Row> upd = updates.get(table);
            final Set<Long> del = deletes.get(table);
            final TableRowsState committed = base.rowsState();
            final int count = committed.size();
            for (int i = 0; i < count; i++) {
                final Long id = Long.valueOf(committed.id(i));
                final Row image = upd == null ? null : upd.get(id);
                final boolean deleted = del != null && del.contains(id);
                if (image != null || deleted) {
                    before.add(committed.row(i));
                    after.add(deleted ? null : image);
                }
            }
        }
        for (final Row row : pendingInserts(table)) {
            before.add(null);
            after.add(row);
        }
    }

    /** Replace a not-yet-committed inserted row (in-transaction UPDATE of a row this txn just inserted). */
    public synchronized void setPendingInsert(final String table, final int index, final Row newRow) {
        snapshotForSavepoint(table);
        final List<Row> ins = inserts.get(table);
        if (ins != null && index >= 0 && index < ins.size()) {
            ins.set(index, newRow);
            statementChange(table).addUpdated();
        }
    }

    /** Drop a not-yet-committed inserted row (in-transaction DELETE of a row this txn just inserted). */
    public synchronized void removePendingInsert(final String table, final int index) {
        snapshotForSavepoint(table);
        final List<Row> ins = inserts.get(table);
        if (ins != null && index >= 0 && index < ins.size()) {
            ins.remove(index);
            statementChange(table).addDeleted();
        }
    }

    /**
     * This transaction's view of {@code table}: committed base rows with this write set's updates applied
     * and deletes removed, then this write set's inserts appended. {@code base} is read once, its rows and their
     * identities at one moment.
     */
    public synchronized List<Row> overlayRows(final String table, final TableStorage base) {
        return overlay(base, inserts.get(table), updates.get(table), deletes.get(table));
    }

    /**
     * The committed rows of {@code table} as this transaction sees them, its inserts left out: its updates applied
     * and the rows it deleted removed, each row with its identity.
     *
     * @param table the table's stored name
     * @param base  the table's committed rows
     * @param ids   receives each row's identity, index-aligned
     * @return the rows
     */
    public synchronized List<Row> overlayCommitted(final String table, final TableStorage base, final List<Long> ids) {
        return overlay(base, updates.get(table), deletes.get(table), ids);
    }

    /** Counts a change of the pending rows; see {@link #viewChanges}. */
    private void viewChanged() {
        viewChanges++;
    }

    /**
     * What this transaction's view of {@code table} says for a plan: read from every row of the view the first time
     * it is asked for, and kept until the transaction changes a pending row or the table's committed rows are
     * written, as {@link TableStorage#columnFact} keeps what the committed rows say. A fact read while either
     * happened is answered and not kept. The facts are the transaction's own and go with it.
     *
     * @param table  the table's stored name
     * @param base   the table's committed rows
     * @param asked  what is asked, the same text for the same question
     * @param reader reads the fact from the view's rows
     * @param <T>    the fact
     * @return the fact, which may be null
     */
    @SuppressWarnings("unchecked")
    public <T> T viewFact(final String table, final TableStorage base, final String asked,
                          final ColumnFactReader<T> reader) {
        final String key = table + '\u0000' + asked;
        // The table's count first, noted as read by the statement: a write that begins after it moves it on.
        final long committed = base.writeCountRead();
        final long own;
        synchronized (this) {
            own = viewChanges;
            final WriteSetViewFact held = viewFacts.get(key);
            if (held != null && held.standsAt(committed, own)) {
                return (T) held.fact();
            }
        }
        TableStorage.noteFactDrawn();
        final T fact = reader.read(overlayRows(table, base));
        synchronized (this) {
            if (viewChanges == own && base.writeCount() == committed && !base.isApplying()) {
                if (viewFacts.size() >= MAX_VIEW_FACTS) {
                    viewFacts.clear();
                }
                viewFacts.put(key, new WriteSetViewFact(committed, own, fact));
            }
        }
        return fact;
    }

    /**
     * Whether this transaction changed nothing in a table, so it sees the rows as committed.
     *
     * @param table the table's stored name
     * @return true where {@link #overlayRows} answers the committed rows alone
     */
    public synchronized boolean leavesUntouched(final String table) {
        final List<Row> ins = inserts.get(table);
        final Map<Long, Row> upd = updates.get(table);
        final Set<Long> del = deletes.get(table);
        return (ins == null || ins.isEmpty()) && (upd == null || upd.isEmpty()) && (del == null || del.isEmpty());
    }

    /** A table's committed rows under one set of pending changes: updates applied, deletes removed, inserts last. */
    private static List<Row> overlay(final TableStorage base, final List<Row> ins, final Map<Long, Row> upd,
                                     final Set<Long> del) {
        // Fast path: the write set holds NOTHING for this table — the base scan copy IS the view,
        // with no per-row id walk and no rowIds copy at all.
        if ((del == null || del.isEmpty()) && (upd == null || upd.isEmpty())) {
            final List<Row> untouched = base.scan();
            if (ins != null && !ins.isEmpty()) {
                untouched.addAll(ins);
            }
            return untouched;
        }

        final List<Row> result = overlay(base, upd, del, null);
        if (ins != null) {
            result.addAll(ins);
        }
        return result;
    }

    /** A table's committed rows under one set of updates and deletes, with their identities where they are asked. */
    private static List<Row> overlay(final TableStorage base, final Map<Long, Row> upd, final Set<Long> del,
                                     final List<Long> ids) {
        // One look at the table for all its rows: asked row by row, each would note the read and take two locks.
        final TableRowsState committed = base.rowsState();
        final int rowCount = committed.size();
        final List<Row> result = new ArrayList<>(rowCount);
        for (int i = 0; i < rowCount; i++) {
            final Long id = Long.valueOf(committed.id(i));
            if (del != null && del.contains(id)) {
                continue;
            }
            final Row updated = upd == null ? null : upd.get(id);
            result.add(updated != null ? updated : committed.row(i));
            if (ids != null) {
                ids.add(id);
            }
        }
        return result;
    }

    /** Flush this write set to the base store (the COMMIT step). */
    public synchronized void applyTo(final StorageEngine storage) {
        applyTo(storage, null);
    }

    /**
     * Flush this write set to the base store, complete at once (see {@link #apply}).
     *
     * @param storage       the tables' storage
     * @param streamManager what captures the changes, or null for nothing
     */
    public synchronized void applyTo(final StorageEngine storage, final StreamManager streamManager) {
        apply(storage, streamManager).end();
    }

    /**
     * Refuses the buffered changes where a table cannot take them, before any table is written (see
     * {@link TableStorage#requireApplicable}): a COMMIT applies every table's or none's.
     *
     * @param storage the tables' storage
     */
    public synchronized void requireApplicable(final StorageEngine storage) {
        for (final String table : changedTables()) {
            if (storage.hasTable(table)) {
                storage.getTableStorage(table)
                    .requireApplicable(updates.get(table), deletes.get(table), inserts.get(table));
            }
        }
    }

    /**
     * Flush this write set to the base store (the COMMIT step): updates, then deletes, then inserts. When
     * {@code streamManager} is non-null, change-tracking (CDC) events are emitted HERE — at apply/commit
     * time, not at DML time — so streams observe only committed changes and a rolled-back write set emits
     * nothing. Pre-change values for updates/deletes are read before the row is mutated. A failure takes back what
     * was written.
     *
     * @param storage       the tables' storage
     * @param streamManager what captures the changes, or null for nothing
     * @return what was written, which the caller ends once its COMMIT is complete, or takes back
     */
    synchronized AppliedWriteSet apply(final StorageEngine storage, final StreamManager streamManager) {
        // A table dropped (or replaced) after these writes were buffered has no storage to flush to —
        // its buffered changes are void. forgetTable() normally purges them at drop time; this is the
        // safety net so a commit can never crash with "Table storage does not exist".
        final Map<String, TableStorage> bases = new LinkedHashMap<>();
        final Set<String> tables = new LinkedHashSet<>();
        tables.addAll(updates.keySet());
        tables.addAll(deletes.keySet());
        tables.addAll(inserts.keySet());
        for (final StatementTableChange change : statementChanges.values()) {
            tables.add(change.getTable());
        }
        for (final String table : tables) {
            if (storage.hasTable(table)) {
                bases.put(table, storage.getTableStorage(table));
            }
        }
        // Readers that do not hold the engine's data see the tables part-way meanwhile (see TableStorage): every
        // table is marked before the first is written and until the commit is complete, so that none of them is read
        // as the commit left it beside another it has yet to reach.
        final AppliedWriteSet applied = new AppliedWriteSet(bases.values());
        final long number = SnapshotSequence.beginCommit();
        try {
            for (final Map.Entry<String, TableStorage> base : bases.entrySet()) {
                applyTo(base.getValue(), base.getKey(), streamManager, number, applied);
            }
        } catch (final RuntimeException | Error notApplied) {
            try {
                applied.undo();
            } finally {
                applied.end();
            }
            throw notApplied;
        } finally {
            SnapshotSequence.endCommit();
        }
        return applied;
    }

    /** Applies the changes buffered for one table to its rows: updates, then deletes, then inserts. */
    private void applyTo(final TableStorage base, final String table, final StreamManager streamManager,
                         final long number, final AppliedWriteSet applied) {
        // Resolve stable ids to positions in ONE pass (O(n)) instead of an O(n) scan per changed row,
        // so a bulk UPDATE/DELETE stays O(n) overall, not O(n^2), and keep those of the changed rows alone.
        // Built only when there are updates or deletes to apply (inserts just append). Updates set-in-place,
        // so the map stays valid for the delete pass; deletes are collected then applied high-to-low so
        // positions don't shift.
        final Map<Long, Row> upd = updates.get(table);
        final Set<Long> del = deletes.get(table);
        final Map<Long, Integer> idToIndex = new HashMap<>();
        final TableRowsState committed = replacesRows(table) ? base.rowsState() : null;
        for (int i = 0; committed != null && i < committed.size(); i++) {
            final Long id = Long.valueOf(committed.id(i));
            if (upd != null && upd.containsKey(id) || del != null && del.contains(id)) {
                idToIndex.put(id, Integer.valueOf(i));
            }
        }

        // Which streams (if any) capture this table is constant for the whole apply —
        // resolved once, and with NO capturing stream the old-image copies and record
        // construction are skipped entirely.
        final List<Stream> capturing = streamManager != null
            ? streamManager.capturingStreams(table) : Collections.emptyList();
        final boolean captured = !capturing.isEmpty();
        final long rowsBefore = base.getRowCount();
        final AppliedRows written = applied.begin(base);
        applied.capturing(capturing);

        // 1. Updates first, written at one stroke.
        if (upd != null) {
            final List<Integer> positions = new ArrayList<>(upd.size());
            final List<Row> images = new ArrayList<>(upd.size());
            final List<Long> ids = new ArrayList<>(upd.size());
            for (final Map.Entry<Long, Row> entry : upd.entrySet()) {
                final Integer idx = idToIndex.get(entry.getKey());
                if (idx != null) {
                    positions.add(idx);
                    images.add(entry.getValue());
                    ids.add(entry.getKey());
                }
            }
            written.updateAll(positions, images);
            for (int i = 0; captured && i < ids.size(); i++) {
                streamManager.trackUpdate(capturing, table, committed.row(positions.get(i).intValue()).copy(),
                    images.get(i), ids.get(i).longValue());
            }
        }

        // 2. Deletes.
        if (del != null && !del.isEmpty()) {
            final List<Integer> indices = new ArrayList<>(del.size());
            for (final Long id : del) {
                final Integer idx = idToIndex.get(id);
                if (idx != null) {
                    indices.add(idx);
                }
            }
            Collections.sort(indices, Collections.reverseOrder());
            // Capture the old images and their identities first, then delete ALL rows in one compaction pass.
            final List<Row> oldRows = new ArrayList<>(indices.size());
            final List<Long> oldIds = new ArrayList<>(indices.size());
            for (final Integer idx : indices) {
                oldRows.add(captured ? base.getRow(idx).copy() : null);
                oldIds.add(captured ? Long.valueOf(base.getRowId(idx)) : null);
            }
            written.deleteAll(indices);
            if (captured) {
                for (int i = 0; i < oldRows.size(); i++) {
                    streamManager.trackDelete(capturing, table, oldRows.get(i), oldIds.get(i).longValue());
                }
            }
        }

        // 3. Inserts appended last.
        final List<Row> ins = inserts.get(table);
        if (ins != null && !ins.isEmpty()) {
            final int first = base.getRowCount();
            written.appendAll(ins);
            for (int i = 0; captured && i < ins.size(); i++) {
                streamManager.trackInsert(capturing, table, ins.get(i), base.getRowId(first + i));
            }
        }
        if (captured) {
            // One version for each statement that wrote the table, in the order they ran (StatementTableChange).
            long rows = rowsBefore;
            for (final StatementTableChange change : statementChanges.values()) {
                if (!change.getTable().equals(table)) {
                    continue;
                }
                final StreamVersion version = change.version(rows, number);
                rows = change.rowsAfter(rows);
                if (version == null) {
                    continue;
                }
                for (final Stream stream : capturing) {
                    stream.addVersion(version);
                }
            }
        }
    }

    /**
     * Follows tables whose storage moved to another key — a rename, a move, a schema's or a database's rename, a
     * swap — so the changes buffered for each, and the lock it holds, are the table's under its new key, and a COMMIT
     * applies them to the table they were made to, whatever another session calls it meanwhile (live-verified).
     *
     * @param moved the old key of each moved table, mapped to its new one
     */
    public synchronized void retarget(final Map<String, String> moved) {
        viewChanged();
        viewFacts.clear();
        for (final String target : moved.values()) {
            concern(target);
        }
        MovedTables.rekey(inserts, moved);
        MovedTables.rekey(updates, moved);
        MovedTables.rekey(deletes, moved);
        final Map<String, StatementTableChange> rekeyed = new LinkedHashMap<>();
        for (final StatementTableChange change : statementChanges.values()) {
            final String target = moved.get(change.getTable());
            final StatementTableChange kept = target == null ? change : change.movedTo(target);
            rekeyed.put(kept.getOrdinal() + ":" + kept.getTable(), kept);
        }
        statementChanges = rekeyed;
        lastChange = null;
        MovedTables.rekey(tableLocks, MovedTables.upperCased(moved));
        lockNotedRaw.clear();
        if (activeSavepoint != null) {
            activeSavepoint.retarget(moved);
        }
        for (final WriteSetSavepoint savepoint : enclosing) {
            savepoint.retarget(moved);
        }
        for (final WriteSetSavepoint savepoint : completed) {
            savepoint.retarget(moved);
        }
    }

    /**
     * The rows this transaction adds to a table's committed ones: its inserts less its deletes.
     *
     * @param table the table's fully-qualified name
     * @return the difference, negative where it deleted more than it inserted
     */
    public synchronized int rowDelta(final String table) {
        final List<Row> ins = inserts.get(table);
        final Set<Long> del = deletes.get(table);
        return (ins == null ? 0 : ins.size()) - (del == null ? 0 : del.size());
    }

    /**
     * The tables written since the last call, by fully-qualified name, and start the record again: what a statement
     * wrote, whose rows its QUERY_HISTORY row counts — a write inside an explicit transaction produces the rows of the
     * table it wrote alone, not those of every table the transaction has written (live-verified).
     *
     * @return the tables
     */
    public synchronized Set<String> takeWrittenTables() {
        final Set<String> taken = new LinkedHashSet<>(writtenTables);
        writtenTables.clear();
        return taken;
    }

    /**
     * Put tables back on the record {@link #takeWrittenTables} reads: a statement's, set aside while a statement it ran
     * counted its own.
     *
     * @param tables the tables, by fully-qualified name
     */
    public synchronized void noteWrittenTables(final Set<String> tables) {
        for (final String table : tables) {
            concern(table);
        }
        writtenTables.addAll(tables);
    }

    /**
     * Forgets the tables that hold no buffered change any more: a statement that was undone leaves its table listed
     * with nothing under it, which still counts as written (see {@link #changedTables}). That is right for a
     * statement that failed, whose lock stays; a statement that only lost its turn to another session's and runs
     * again holds nothing meanwhile.
     */
    public synchronized void forgetEmptyTables() {
        viewChanged();
        final Iterator<Map.Entry<String, List<Row>>> inserted = inserts.entrySet().iterator();
        while (inserted.hasNext()) {
            if (inserted.next().getValue().isEmpty()) {
                inserted.remove();
            }
        }
        final Iterator<Map.Entry<String, Map<Long, Row>>> updated = updates.entrySet().iterator();
        while (updated.hasNext()) {
            if (updated.next().getValue().isEmpty()) {
                updated.remove();
            }
        }
        final Iterator<Map.Entry<String, Set<Long>>> deleted = deletes.entrySet().iterator();
        while (deleted.hasNext()) {
            if (deleted.next().getValue().isEmpty()) {
                deleted.remove();
            }
        }
    }

    /** The fully-qualified names of every table this write set holds a buffered insert, update, or delete for. */
    public synchronized Set<String> changedTables() {
        final Set<String> out = new LinkedHashSet<>();
        out.addAll(inserts.keySet());
        out.addAll(updates.keySet());
        out.addAll(deletes.keySet());
        return out;
    }

    /**
     * The fully-qualified names of every table {@link #applyTo} writes: those with a buffered change, and those a
     * statement noted a change of that left no row changed.
     *
     * @return the names
     */
    public synchronized Set<String> appliedTables() {
        final Set<String> out = changedTables();
        for (final StatementTableChange change : statementChanges.values()) {
            out.add(change.getTable());
        }
        return out;
    }

    public synchronized boolean isEmpty() {
        return inserts.isEmpty() && updates.isEmpty() && deletes.isEmpty();
    }

    /**
     * Whether a statement noted a table it wrote, or changed one: a COMMIT then writes the versions of the
     * statements, a statement that changed no row included (see StatementTableChange).
     *
     * @return whether one did
     */
    public synchronized boolean notesStatements() {
        return !statementChanges.isEmpty();
    }

    /**
     * The statement that noted its tables did not end: no DML statement ran against them at its instant (see
     * Table#forgetDmlRan).
     *
     * @param storage the tables' storage
     * @param instant the statement's instant
     */
    synchronized void forgetStatementsRan(final StorageEngine storage, final Instant instant) {
        for (final StatementTableChange change : statementChanges.values()) {
            if (storage.hasTable(change.getTable())) {
                storage.getTableStorage(change.getTable()).metadata().forgetDmlRan(instant);
            }
        }
    }

    public synchronized void clear() {
        viewChanged();
        viewFacts.clear();
        inserts.clear();
        updates.clear();
        deletes.clear();
        statementChanges.clear();
        lastChange = null;
        tableLocks.clear();
        lockNotedRaw.clear();
        forgetStatements();
    }

    /** Let go of every completed statement's savepoint: no point before now can be read any more. */
    private void forgetStatements() {
        completed.clear();
        keptEntries = 0;
        lastForgotten = statementOrdinal;
    }

    /**
     * A statement savepoint: a copy of this write set's structure (Rows are shared — they're built fresh
     * per change and never mutated in place). Pairs with {@link #restoreFrom} for statement-level rollback
     * (a failed statement inside an explicit transaction undoes only itself and keeps the txn open).
     */
    public synchronized TransactionWriteSet copy() {
        final TransactionWriteSet c = new TransactionWriteSet();
        for (final Map.Entry<String, List<Row>> e : inserts.entrySet()) {
            c.inserts.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        for (final Map.Entry<String, Map<Long, Row>> e : updates.entrySet()) {
            c.updates.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }
        for (final Map.Entry<String, Set<Long>> e : deletes.entrySet()) {
            c.deletes.put(e.getKey(), new HashSet<>(e.getValue()));
        }
        for (final Map.Entry<String, StatementTableChange> e : statementChanges.entrySet()) {
            c.statementChanges.put(e.getKey(), e.getValue().movedTo(e.getValue().getTable()));
        }
        c.tableLocks.putAll(tableLocks);
        return c;
    }

    /** Restore this write set's contents from a {@link #copy} savepoint (statement-level rollback). */
    public synchronized void restoreFrom(final TransactionWriteSet savepoint) {
        clear();
        for (final Map.Entry<String, List<Row>> e : savepoint.inserts.entrySet()) {
            inserts.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        for (final Map.Entry<String, Map<Long, Row>> e : savepoint.updates.entrySet()) {
            updates.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }
        for (final Map.Entry<String, Set<Long>> e : savepoint.deletes.entrySet()) {
            deletes.put(e.getKey(), new HashSet<>(e.getValue()));
        }
        for (final Map.Entry<String, StatementTableChange> e : savepoint.statementChanges.entrySet()) {
            statementChanges.put(e.getKey(), e.getValue().movedTo(e.getValue().getTable()));
        }
        tableLocks.putAll(savepoint.tableLocks);
    }
}
