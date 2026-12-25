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
package dev.frostlake.executor;

import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.SnapshotSequence;
import dev.frostlake.values.RecentTimestamps;
import dev.frostlake.values.VariantValue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps what a refresh of a dynamic table left and tells what it changed: the rows it read against the rows the
 * table held.
 *
 * <p>Each row read is matched with a row held of the same content, in order, the first row of a content with the
 * first held: a matched row stays in the micro-partition it lay in, a row matching none is inserted, and a held row
 * nothing matched is deleted. The rows that stand where they stood are matched as they are met; the rest are looked
 * up by a hash of their values, drawn once per row, so a refresh costs one pass over the rows read and one over the
 * rows held however many of them changed.
 *
 * <p>A refresh keeps its rows for a read at a later point (see {@link DynamicTable#refreshAt}). A row the refresh
 * before held with the very same values is kept as that refresh's own list, so the two share it; a refresh keeps
 * lists of its own only for the rows it inserted and for a row whose values, though equal, are spelled another way.
 * A refresh that reads nothing ({@link #unchanged}) shares every row.
 */
final class DynamicTableRefreshRecorder {

    /** How many held rows may share one hash of their plain values before their semi-structured values are hashed too. */
    private static final int CROWDED = 32;
    /** The classes whose equal values are one value in every respect, so a row holding them may be kept once. */
    private static final Set<Class<?>> PLAIN = Set.of(String.class, Boolean.class, Long.class, Integer.class,
        Short.class, Byte.class, BigInteger.class, BigDecimal.class, Double.class, Float.class, LocalDate.class,
        LocalTime.class, LocalDateTime.class, OffsetDateTime.class, ZonedDateTime.class, Instant.class);

    private DynamicTableRefreshRecorder() {
    }

    /**
     * Whether the rows the table's next refresh is compared with are the rows of its last refresh, so that a refresh
     * with nothing new to read may keep both as they are.
     *
     * @param dynamicTable the dynamic table
     * @param last         its last refresh
     * @return whether the two are in step
     */
    static boolean inStep(final DynamicTable dynamicTable, final DynamicTableRefresh last) {
        return dynamicTable.getRefreshImage() != null && dynamicTable.getRefreshImage().size() == last.size();
    }

    /**
     * Records a refresh that read nothing because nothing the table reads changed: the table keeps the rows of its
     * last refresh, each in the micro-partition it lay in, and the refresh holds those rows themselves.
     *
     * @param dynamicTable the dynamic table
     * @param last         its last refresh, in step with the rows held (see {@link #inStep})
     */
    static void unchanged(final DynamicTable dynamicTable, final DynamicTableRefresh last) {
        unchanged(dynamicTable, last, now());
    }

    /** {@link #unchanged(DynamicTable, DynamicTableRefresh)} for a refresh that ran at a given moment. */
    static void unchanged(final DynamicTable dynamicTable, final DynamicTableRefresh last, final long millis) {
        dynamicTable.keepRefresh(last.again(SnapshotSequence.mark(), millis));
        dynamicTable.partitions();
    }

    /**
     * Records a refresh over the rows it read.
     *
     * @param dynamicTable the dynamic table
     * @param rows         the rows the refresh read
     * @param identified   the same rows with their identities, or null when not known
     * @return the rows inserted, copied and deleted, then the partitions added and removed; null when nothing changed
     */
    static long[] record(final DynamicTable dynamicTable, final List<Row> rows,
                         final List<JoinedViewRow> identified) {
        return publish(dynamicTable, diff(dynamicTable, rows, identified));
    }

    /**
     * Compares the rows a refresh read with the rows the table holds, changing nothing of the table.
     *
     * @param dynamicTable the dynamic table
     * @param rows         the rows the refresh read
     * @param identified   the same rows with their identities, or null when not known
     * @return what the refresh will leave once it is published
     */
    static DynamicTableRefreshComputed diff(final DynamicTable dynamicTable, final List<Row> rows,
                                            final List<JoinedViewRow> identified) {
        final boolean known = identified != null && identified.size() == rows.size();
        final int count = rows.size();
        final DynamicTableRefresh last = dynamicTable.lastRefresh();
        final List<List<Object>> before = dynamicTable.getRefreshImage() == null
            ? new ArrayList<List<Object>>() : dynamicTable.getRefreshImage();
        // The micro-partition each held row lies in; an image kept without them is one partition.
        final List<Long> beforePartitions = heldPartitions(dynamicTable, before.size());
        final List<List<Object>> image = new ArrayList<>(count);
        for (int r = 0; r < count; r++) {
            image.add(normalized(known ? identified.get(r).row.getValues() : rows.get(r).getValues()));
        }
        final int[] matched = new int[count];
        final boolean[] kept = new boolean[before.size()];
        // The rows that stand where they stood: while every row before one is matched in place, the first held row
        // of its content no row has taken is the one at its own place.
        int standing = 0;
        final int common = Math.min(count, before.size());
        while (standing < common && before.get(standing).equals(image.get(standing))) {
            matched[standing] = standing;
            kept[standing] = true;
            standing++;
        }
        final long inserted = matchRest(before, image, standing, matched, kept);
        // What the refresh left is kept for a read or a stream at a point after it, by each row's identity where the
        // rows are known by one; a row held before with the very same values is kept as the list held.
        final boolean shares = last != null && last.size() == before.size();
        final List<List<Object>> values = new ArrayList<>(count);
        final List<String> ids = known ? new ArrayList<String>(count) : null;
        for (int r = 0; r < count; r++) {
            final List<Object> read = known ? identified.get(r).row.getValues() : rows.get(r).getValues();
            final int at = matched[r];
            if (at >= 0) {
                image.set(r, before.get(at));
            }
            if (shares && at >= 0 && sameValues(last.rowAt(at), read)) {
                values.add(last.rowAt(at));
            } else if (at < 0 && comparedAsItIs(image.get(r), read)) {
                // A row that comes and is compared by its own values is kept once: the list made to compare it.
                values.add(image.get(r));
            } else {
                values.add(new ArrayList<>(read));
            }
            if (known) {
                final String id = identified.get(r).id;
                ids.add(shares && at >= 0 && id.equals(last.rowIdAt(at)) ? last.rowIdAt(at) : id);
            }
        }
        final Set<Long> touched = new LinkedHashSet<>();
        long deleted = 0;
        for (int i = 0; i < before.size(); i++) {
            if (!kept[i]) {
                deleted++;
                touched.add(beforePartitions.get(i));
            }
        }
        final List<Long> laid = new ArrayList<>(count);
        if (inserted == 0 && deleted == 0) {
            for (int r = 0; r < count; r++) {
                laid.add(beforePartitions.get(matched[r]));
            }
            return comparedWith(matched, beforePartitions, new DynamicTableRefreshComputed(last, values, ids, image, laid, null, null, null));
        }
        if (dynamicTable.refreshesFull()) {
            for (int r = 0; r < count; r++) {
                laid.add(DynamicTableRefreshComputed.FRESH);
            }
            return comparedWith(matched, beforePartitions, new DynamicTableRefreshComputed(last, values, ids, image, laid, new long[] {count, 0,
                before.size(), image.isEmpty() ? 0 : 1, new LinkedHashSet<Long>(beforePartitions).size()}, null, null));
        }
        long copied = 0;
        for (int r = 0; r < count; r++) {
            final Long was = matched[r] < 0 ? null : beforePartitions.get(matched[r]);
            if (was != null && !touched.contains(was)) {
                laid.add(was);
            } else {
                copied += was == null ? 0 : 1;
                laid.add(DynamicTableRefreshComputed.FRESH);
            }
        }
        return comparedWith(matched, beforePartitions, new DynamicTableRefreshComputed(last, values, ids, image, laid,
            new long[] {inserted, copied, deleted, inserted + copied > 0 ? 1 : 0, touched.size()}, null, null));
    }

    /** Keeps with a computed refresh how its rows were matched with the rows held, which its record in a log tells. */
    private static DynamicTableRefreshComputed comparedWith(final int[] matched, final List<Long> heldPartitions,
                                                            final DynamicTableRefreshComputed computed) {
        computed.matched = matched;
        computed.heldPartitions = heldPartitions;
        return computed;
    }

    /**
     * The micro-partition each row the table holds lies in, as a refresh being computed reads them: rows kept with no
     * partitions are one partition, which is numbered when the refresh is published.
     *
     * @param dynamicTable the dynamic table
     * @param held         how many rows the table holds
     * @return the partitions, in step with the rows held
     */
    static List<Long> heldPartitions(final DynamicTable dynamicTable, final int held) {
        final List<Long> partitions = dynamicTable.getImagePartitions();
        if (held == 0) {
            return new ArrayList<Long>();
        }
        if (partitions != null && partitions.size() == held) {
            return partitions;
        }
        final List<Long> whole = new ArrayList<>(held);
        for (int i = 0; i < held; i++) {
            whole.add(DynamicTableRefreshComputed.WHOLE);
        }
        return whole;
    }

    /**
     * Puts a computed refresh in place: the table holds its rows, keeps it for a read at a later point, and each
     * row lies in the partition computed for it.
     *
     * @param dynamicTable the dynamic table
     * @param computed     what the refresh computed, from the state the table is in still
     * @return the rows inserted, copied and deleted, then the partitions added and removed; null when nothing changed
     */
    static long[] publish(final DynamicTable dynamicTable, final DynamicTableRefreshComputed computed) {
        return publish(dynamicTable, computed, now());
    }

    /** The moment a refresh is put in place: the clock's, or in a replay of a log its statement's own instant. */
    static long now() {
        return StatementClock.isReplay() ? StatementClock.instant().toEpochMilli() : System.currentTimeMillis();
    }

    /** {@link #publish(DynamicTable, DynamicTableRefreshComputed)} for a refresh that ran at a given moment. */
    static long[] publish(final DynamicTable dynamicTable, final DynamicTableRefreshComputed computed,
                          final long millis) {
        // Where the refresh falls among the snapshots is drawn before the partitions it makes are numbered.
        final long sequence = SnapshotSequence.mark();
        final int held = dynamicTable.getRefreshImage() == null ? 0 : dynamicTable.getRefreshImage().size();
        if (held > 0 && (dynamicTable.getImagePartitions() == null
                || dynamicTable.getImagePartitions().size() != held)) {
            // Rows kept with no partitions are one partition, numbered now.
            dynamicTable.partitions();
        }
        final Long whole = held > 0 ? dynamicTable.getImagePartitions().get(0) : null;
        if (computed.removedAt != null && computed.before != null) {
            dynamicTable.keepChangedRefresh(DynamicTableRefresh.changing(sequence, millis, computed.values,
                computed.ids, computed.before, computed.removedAt, computed.addedAt));
        } else {
            dynamicTable.keepRefresh(DynamicTableRefresh.keeping(sequence, millis, computed.values, computed.ids));
        }
        dynamicTable.setRefreshImage(computed.image);
        dynamicTable.setRefreshedRows(computed.image.size());
        final Long fresh = computed.changed == null ? null : Long.valueOf(SnapshotSequence.mark());
        final List<Long> laid = computed.laid;
        for (int r = 0; r < laid.size(); r++) {
            final Long partition = laid.get(r);
            if (partition == DynamicTableRefreshComputed.FRESH) {
                laid.set(r, fresh);
            } else if (partition == DynamicTableRefreshComputed.WHOLE) {
                laid.set(r, whole);
            }
        }
        dynamicTable.setImagePartitions(laid);
        return computed.changed;
    }

    /**
     * Matches the rows read from {@code from} on with the rows held from {@code from} on, each with the first held
     * row of its content no row read has taken.
     *
     * @return how many of the rows read matched none
     */
    private static long matchRest(final List<List<Object>> before, final List<List<Object>> image, final int from,
                                  final int[] matched, final boolean[] kept) {
        final int count = image.size();
        if (from >= count) {
            return 0;
        }
        final int heldCount = before.size() - from;
        if (heldCount <= 0) {
            Arrays.fill(matched, from, count, -1);
            return count - from;
        }
        final int[] heldHashes = new int[heldCount];
        boolean plain = true;
        for (int i = 0; i < heldCount; i++) {
            final List<Object> row = before.get(from + i);
            heldHashes[i] = plainHash(row);
            plain = plain && !holdsVariant(row);
        }
        // Rows that differ only in a semi-structured value share the hash of their plain values: where too many do,
        // every value is hashed, which costs each semi-structured value its comparison key.
        final boolean whole = !plain && crowded(heldHashes);
        final Map<RefreshRowKey, RefreshRowPlaces> held = new HashMap<>(heldCount * 2);
        for (int i = 0; i < heldCount; i++) {
            final List<Object> row = before.get(from + i);
            final RefreshRowKey key = new RefreshRowKey(row, whole ? row.hashCode() : heldHashes[i]);
            final RefreshRowPlaces places = held.get(key);
            if (places == null) {
                held.put(key, new RefreshRowPlaces(from + i));
            } else {
                places.add(from + i);
            }
        }
        long inserted = 0;
        for (int r = from; r < count; r++) {
            final List<Object> row = image.get(r);
            final RefreshRowPlaces places = held.get(new RefreshRowKey(row, whole ? row.hashCode() : plainHash(row)));
            final int at = places == null ? -1 : places.take();
            matched[r] = at;
            if (at >= 0) {
                kept[at] = true;
            } else {
                inserted++;
            }
        }
        return inserted;
    }

    /** A hash of a row's values that are not semi-structured: equal rows share it. */
    static int plainHash(final List<Object> row) {
        int hash = 1;
        for (final Object value : row) {
            hash = 31 * hash + (value == null ? 0 : value instanceof VariantValue ? 7 : value.hashCode());
        }
        return hash;
    }

    private static boolean holdsVariant(final List<Object> row) {
        for (final Object value : row) {
            if (value instanceof VariantValue) {
                return true;
            }
        }
        return false;
    }

    /** Whether more than a few rows share one hash. */
    private static boolean crowded(final int[] hashes) {
        final int[] sorted = hashes.clone();
        Arrays.sort(sorted);
        int run = 1;
        for (int i = 1; i < sorted.length; i++) {
            run = sorted[i] == sorted[i - 1] ? run + 1 : 1;
            if (run > CROWDED) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a row read holds the very values a held row does, each of the same class and spelling, so that keeping
     * the held list in its place changes nothing a read of the table answers. The two are equal as the refresh
     * matches rows already; this tells apart what that equality takes for one: a number of another class or scale,
     * a semi-structured value written another way.
     */
    static boolean sameValues(final List<Object> held, final List<Object> read) {
        if (held.size() != read.size()) {
            return false;
        }
        for (int i = 0; i < held.size(); i++) {
            final Object was = held.get(i);
            final Object now = read.get(i);
            if (was == now) {
                continue;
            }
            if (was == null || now == null || was.getClass() != now.getClass()) {
                return false;
            }
            if (was instanceof VariantValue) {
                if (!((VariantValue) was).text().equals(((VariantValue) now).text())) {
                    return false;
                }
            } else if (!PLAIN.contains(was.getClass()) || !was.equals(now)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a row as it is compared holds the very values the row itself does, each the same object or an equal
     * timestamp, so that one list may stand for both.
     *
     * @param compared the row as {@link #normalized} made it
     * @param values   the row's values
     * @return whether comparing changed none of them
     */
    static boolean comparedAsItIs(final List<Object> compared, final List<Object> values) {
        for (int i = 0; i < compared.size(); i++) {
            final Object value = compared.get(i);
            // A timestamp is compared as itself, though the one kept may be an equal one kept before.
            if (value != values.get(i) && !(value instanceof LocalDateTime && value.equals(values.get(i)))) {
                return false;
            }
        }
        return true;
    }

    static List<Object> normalized(final List<Object> values) {
        final List<Object> normalized = new ArrayList<>(values.size());
        for (final Object value : values) {
            // Rows read from one scan, or loaded by one batch, hold a few timestamps between them: an equal one
            // kept a moment ago stands for this one.
            normalized.add(value == null ? null : value instanceof LocalDateTime
                ? RecentTimestamps.shared((LocalDateTime) value) : ValueComparisons.normalizeValueForDistinct(value));
        }
        return normalized;
    }
}
