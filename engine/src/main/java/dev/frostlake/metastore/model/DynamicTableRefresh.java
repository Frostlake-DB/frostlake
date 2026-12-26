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

import dev.frostlake.storage.ChunkBoundsSource;
import dev.frostlake.values.VariantValue;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One refresh of a dynamic table as a read at a past point sees it: where it falls in the order table snapshots are
 * taken in, when it ran, and the rows it left (see {@link DynamicTable#refreshAt}).
 */
public final class DynamicTableRefresh {

    /** Numbers the lists of rows the refreshes of an engine keep (see {@link #rowsVersion()}). */
    private static final AtomicLong VERSIONS = new AtomicLong();
    /** How many rows {@link #sharing} compared. */
    private static final AtomicLong ROWS_COMPARED = new AtomicLong();

    private final long sequence;
    private final long millis;
    private final List<List<Object>> rows;
    private final List<String> rowIds;
    /** The number of {@link #rows}: two refreshes that keep one list of rows share it. */
    private final long rowsVersion;
    /** What this refresh changed in the rows of the refresh before it, or null where it was not kept. */
    private final DynamicTableRefreshChange change;
    /** The statistics of {@link #rows} by chunk, which refreshes that keep one list of rows share. */
    private final RefreshRowBounds bounds;

    /**
     * @param sequence where the refresh falls in the order table snapshots are taken in
     * @param millis   when it ran, in epoch milliseconds
     * @param rows     the rows it left, each as its values
     */
    public DynamicTableRefresh(final long sequence, final long millis, final List<List<Object>> rows) {
        this(sequence, millis, rows, null);
    }

    /**
     * @param sequence where the refresh falls in the order table snapshots are taken in
     * @param millis   when it ran, in epoch milliseconds
     * @param rows     the rows it left, each as its values
     * @param rowIds   each row's identity, the table rows it reads, in the rows' order; null when not known
     */
    public DynamicTableRefresh(final long sequence, final long millis, final List<List<Object>> rows,
                               final List<String> rowIds) {
        this(sequence, millis, copied(rows), rowIds == null || rowIds.size() != rows.size() ? null
            : new ArrayList<>(rowIds), true);
    }

    /** A refresh over lists it keeps as they are handed to it: nothing changes them after. */
    private DynamicTableRefresh(final long sequence, final long millis, final List<List<Object>> rows,
                                final List<String> rowIds, final boolean kept) {
        this(sequence, millis, rows, rowIds, VERSIONS.incrementAndGet(), null);
    }

    private DynamicTableRefresh(final long sequence, final long millis, final List<List<Object>> rows,
                                final List<String> rowIds, final long rowsVersion,
                                final DynamicTableRefreshChange change) {
        this(sequence, millis, rows, rowIds, rowsVersion, change, new RefreshRowBounds(rows));
    }

    private DynamicTableRefresh(final long sequence, final long millis, final List<List<Object>> rows,
                                final List<String> rowIds, final long rowsVersion,
                                final DynamicTableRefreshChange change, final RefreshRowBounds bounds) {
        this.sequence = sequence;
        this.millis = millis;
        this.rows = rows;
        this.rowIds = rowIds;
        this.rowsVersion = rowsVersion;
        this.change = change;
        this.bounds = bounds;
    }

    private static List<List<Object>> copied(final List<List<Object>> rows) {
        final List<List<Object>> copy = new ArrayList<>(rows.size());
        for (final List<Object> row : rows) {
            copy.add(new ArrayList<>(row));
        }
        return copy;
    }

    /**
     * A refresh over rows handed over to it: the lists are kept as they are, so the caller changes none of them
     * after, and a row the refresh before held unchanged may be that refresh's own list — the two then keep one row
     * between them, as two snapshots of a table share the rows no write touched.
     *
     * @param sequence where the refresh falls in the order table snapshots are taken in
     * @param millis   when it ran, in epoch milliseconds
     * @param rows     the rows it left, each as its values
     * @param rowIds   each row's identity, in the rows' order; null when not known
     * @return the refresh
     */
    public static DynamicTableRefresh keeping(final long sequence, final long millis, final List<List<Object>> rows,
                                              final List<String> rowIds) {
        return new DynamicTableRefresh(sequence, millis, rows,
            rowIds == null || rowIds.size() != rows.size() ? null : rowIds, true);
    }

    /**
     * This refresh's rows at another point: what a refresh that found nothing new leaves. It holds the same rows and
     * identities, not copies of them, so it keeps nothing the refresh before does not.
     *
     * @param sequence where the later refresh falls in the order table snapshots are taken in
     * @param millis   when it ran, in epoch milliseconds
     * @return the later refresh
     */
    public DynamicTableRefresh again(final long sequence, final long millis) {
        return new DynamicTableRefresh(sequence, millis, rows, rowIds, rowsVersion, change, bounds);
    }

    /**
     * The statistics of the rows the refresh left, by chunk of consecutive positions (see {@link RefreshRowBounds}):
     * what a scan of the table that filters on a clustering key asks before it reads a chunk's rows.
     *
     * @return what knows each chunk's least and greatest value of a column
     */
    public ChunkBoundsSource rowBounds() {
        return bounds;
    }

    /**
     * How wide the refresh's rows are, read from them once however many reads ask (see
     * {@link RefreshRowBounds#width}).
     *
     * @return the number of cells every row holds, or -1 where the rows are not all of one width or there is none
     */
    public int rowsWidth() {
        return bounds.width();
    }

    /**
     * How many times the rows of a refresh were read for their width, by any engine of this process: a count for
     * tests of what a read costs.
     *
     * @return the count
     */
    public static long widthsRead() {
        return RefreshRowBounds.widthsRead();
    }

    /**
     * The refresh's rows laid out grouped by a column of a clustering key (see {@link GroupedRows}): one pass over
     * the rows, no row copied.
     *
     * @param column the position of the column
     * @return the grouped rows; they hold this refresh's own list where it stands grouped already
     */
    GroupedRows groupedBy(final int column) {
        final List<List<Object>> grouped = RowGrouping.grouped(rows, column);
        return new GroupedRows(rowsVersion, column, grouped, grouped == rows ? bounds : new RefreshRowBounds(grouped));
    }

    /**
     * Whether the statistics of a column over the refresh's rows have been drawn.
     *
     * @param column the column's position in a row
     * @return whether a scan has asked for them
     */
    public boolean knowsRowBounds(final int column) {
        return bounds.knows(column);
    }

    /**
     * A refresh over rows handed over to it (see {@link #keeping}) that knows what it changed in the rows of the
     * refresh before it, so a reader of that refresh's rows follows the change without comparing the two.
     *
     * @param sequence where the refresh falls in the order table snapshots are taken in
     * @param millis   when it ran, in epoch milliseconds
     * @param rows     the rows it left, each as its values
     * @param rowIds   each row's identity, in the rows' order; null when not known
     * @param before   the refresh before it
     * @param removed  the places, in that refresh's rows and rising, of the rows this one no longer holds
     * @param added    the places, in this refresh's rows and rising, of the rows that one did not hold
     * @return the refresh
     */
    public static DynamicTableRefresh changing(final long sequence, final long millis,
                                               final List<List<Object>> rows, final List<String> rowIds,
                                               final DynamicTableRefresh before, final int[] removed,
                                               final int[] added) {
        return new DynamicTableRefresh(sequence, millis, rows,
            rowIds == null || rowIds.size() != rows.size() ? null : rowIds, VERSIONS.incrementAndGet(),
            new DynamicTableRefreshChange(before.rowsVersion, removed, added));
    }

    /**
     * The number of the list of rows this refresh keeps: a refresh that found nothing new keeps the list, and the
     * number, of the one before it.
     *
     * @return the number
     */
    public long rowsVersion() {
        return rowsVersion;
    }

    /**
     * What this refresh changed in the rows of another, where it was computed from them and kept the change.
     *
     * @param before a refresh of the table
     * @return the change, or null where this refresh does not know its rows as a change of that refresh's
     */
    public DynamicTableRefreshChange changeSince(final DynamicTableRefresh before) {
        return change != null && change.since() == before.rowsVersion ? change : null;
    }

    /** The rows the refresh left, each as its values: the list itself, which nothing changes. */
    public List<List<Object>> heldRows() {
        return Collections.unmodifiableList(rows);
    }

    /**
     * The very list the refresh keeps its rows in, for a later refresh that takes over what stays of it: no caller
     * changes it.
     *
     * @return the rows
     */
    public List<List<Object>> keptRows() {
        return rows;
    }

    /** The very list the refresh keeps its rows' identities in, or null; no caller changes it. */
    public List<String> keptRowIds() {
        return rowIds;
    }

    /** How many rows the refresh left. */
    public int size() {
        return rows.size();
    }

    /**
     * One row as the refresh keeps it: the list itself, which a reader copies before it changes anything.
     *
     * @param index the row's place
     * @return the row's values
     */
    public List<Object> rowAt(final int index) {
        return rows.get(index);
    }

    /**
     * One row's identity as the refresh keeps it.
     *
     * @param index the row's place
     * @return the identity, or null when the refresh's rows are not known by identity
     */
    public String rowIdAt(final int index) {
        return rowIds == null ? null : rowIds.get(index);
    }

    /** Whether the refresh's rows are known by identity (see {@link #getRowIds()}). */
    public boolean hasRowIds() {
        return rowIds != null;
    }

    /**
     * Whether this refresh holds the very rows another does, none copied: true of a refresh that found nothing new
     * and the one before it.
     *
     * @param other the other refresh
     * @return whether the two keep one list of rows
     */
    public boolean holdsRowsOf(final DynamicTableRefresh other) {
        return rows == other.rows;
    }

    /**
     * This refresh, holding once what the refresh before it holds too. A table keeps many refreshes for the reads
     * at a past point, and most rows of one are the rows of the one before: a row that stands where it stood, or
     * anywhere in the refresh before, with the same values is kept as that refresh's row, and where every row is,
     * the two refreshes keep one list. What a read of either refresh answers is the same as before.
     *
     * @param before the refresh kept before this one, or null for none
     * @return the refresh to keep in place of this one
     */
    public DynamicTableRefresh sharing(final DynamicTableRefresh before) {
        if (before == null || before == this || holdsSameAs(before)) {
            return this;
        }
        ROWS_COMPARED.addAndGet(rows.size());
        final int count = rows.size();
        final int overlap = Math.min(count, before.rows.size());
        final List<List<Object>> kept = new ArrayList<>(count);
        int own = 0;
        for (int i = 0; i < count; i++) {
            final List<Object> row = rows.get(i);
            if (i < overlap && sameValues(before.rows.get(i), row)) {
                kept.add(before.rows.get(i));
            } else {
                kept.add(row);
                own++;
            }
        }
        if (own > 0 && !before.rows.isEmpty()) {
            // The rows that moved: found by their values among the rows of the refresh before.
            final Map<List<Object>, List<List<Object>>> held = new HashMap<>();
            for (final List<Object> row : before.rows) {
                List<List<Object>> equal = held.get(row);
                if (equal == null) {
                    equal = new ArrayList<>(1);
                    held.put(row, equal);
                }
                equal.add(row);
            }
            for (int i = 0; i < count; i++) {
                final List<Object> row = kept.get(i);
                if (row != rows.get(i)) {
                    continue;
                }
                final List<List<Object>> equal = held.get(row);
                if (equal == null) {
                    continue;
                }
                for (final List<Object> candidate : equal) {
                    if (sameValues(candidate, row)) {
                        kept.set(i, candidate);
                        own--;
                        break;
                    }
                }
            }
        }
        final List<String> ids = rowIds != null && rowIds.equals(before.rowIds) ? before.rowIds : rowIds;
        if (own == 0 && count == before.rows.size() && sameRows(kept, before.rows)) {
            return new DynamicTableRefresh(sequence, millis, before.rows, ids, before.rowsVersion, before.change,
                before.bounds);
        }
        return new DynamicTableRefresh(sequence, millis, kept, ids, true);
    }

    /**
     * How many of this refresh's rows are the very rows another refresh holds, position by position where the two
     * keep one list of them and anywhere in the other refresh else.
     *
     * @param other another refresh of the table
     * @return the count
     */
    public int rowsSharedWith(final DynamicTableRefresh other) {
        if (rows == other.rows) {
            return rows.size();
        }
        final Map<List<Object>, Boolean> theirs = new IdentityHashMap<>();
        for (final List<Object> row : other.rows) {
            theirs.put(row, Boolean.TRUE);
        }
        int shared = 0;
        for (final List<Object> row : rows) {
            if (theirs.containsKey(row)) {
                shared++;
            }
        }
        return shared;
    }

    /**
     * Whether this refresh holds the very list of rows and the very list of identities another does, which a refresh
     * that found nothing new does with the one before it: told without looking at a row.
     *
     * @param other the other refresh
     * @return whether the two keep the same lists
     */
    public boolean holdsSameAs(final DynamicTableRefresh other) {
        return rows == other.rows && rowIds == other.rowIds;
    }

    /**
     * How many rows were compared to find those a refresh shares with the one before it, in this JVM: a count for tests
     * of what keeping a refresh costs.
     *
     * @return the count
     */
    public static long rowsCompared() {
        return ROWS_COMPARED.get();
    }

    /** Whether this refresh and another keep one list of rows: nothing changed between them. */
    public boolean keepsOneListWith(final DynamicTableRefresh other) {
        return rows == other.rows;
    }

    private static boolean sameRows(final List<List<Object>> left, final List<List<Object>> right) {
        for (int i = 0; i < left.size(); i++) {
            if (left.get(i) != right.get(i)) {
                return false;
            }
        }
        return true;
    }

    /** Whether two rows hold the same values, each standing for the other wherever it is read. */
    private static boolean sameValues(final List<Object> left, final List<Object> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (!sameValue(left.get(i), right.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether two values are one wherever they are read: the same object, or two of one plain kind - a text, a
     * number, a boolean, a date or a time - that are equal as that kind is, a number's scale and a zero's sign
     * included, or two semi-structured values that hold the same (see {@link VariantValue#holdsSameAs}). Any other
     * kind is the same only as the same object.
     */
    private static boolean sameValue(final Object left, final Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null || left.getClass() != right.getClass()) {
            return false;
        }
        if (left instanceof VariantValue) {
            return ((VariantValue) left).holdsSameAs((VariantValue) right);
        }
        if (left instanceof String || left instanceof Long || left instanceof Integer || left instanceof Boolean
                || left instanceof BigDecimal || left instanceof Double || left instanceof LocalDateTime
                || left instanceof LocalDate || left instanceof LocalTime || left instanceof OffsetDateTime
                || left instanceof ZonedDateTime || left instanceof Instant) {
            return left.equals(right);
        }
        return false;
    }

    /**
     * Each row's identity, in the order of {@link #getRows()}: a digest of the identities of the table rows it reads,
     * which outlives an UPDATE of them; null when the refresh's rows are not known by identity.
     *
     * @return the identities, or null
     */
    public List<String> getRowIds() {
        return rowIds == null ? null : new ArrayList<>(rowIds);
    }

    /** Where the refresh falls in the order table snapshots are taken in. */
    public long getSequence() {
        return sequence;
    }

    /** When the refresh ran, in epoch milliseconds. */
    public long getMillis() {
        return millis;
    }

    /** The rows the refresh left, each as its values. */
    public List<List<Object>> getRows() {
        final List<List<Object>> copy = new ArrayList<>();
        for (final List<Object> row : rows) {
            copy.add(new ArrayList<>(row));
        }
        return copy;
    }
}
