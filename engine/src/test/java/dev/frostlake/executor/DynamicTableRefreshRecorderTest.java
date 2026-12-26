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
import dev.frostlake.metastore.model.RefreshMode;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.SnapshotSequence;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a refresh records of the rows it read against the rows the table held: the same inserted, copied and deleted
 * rows and the same micro-partitions as matching every row with every held row of its content in order tells, and
 * a row that stayed kept once between the refresh and the one before.
 */
public class DynamicTableRefreshRecorderTest {

    private static final String[] TEXTS = {"{\"a\":1}", "{\"a\":1.0}", "{\"a\":2}", "{\"b\":[1,2]}", "\"x\"",
        "{\"a\":1,\"b\":2}", "{\"b\":2,\"a\":1}"};

    private static DynamicTable table(final boolean full) {
        final DynamicTable table = new DynamicTable("T", "SELECT 1", "1 minute", "WH");
        table.setRefreshMode(full ? RefreshMode.FULL : RefreshMode.INCREMENTAL);
        return table;
    }

    private static List<Object> normalized(final List<Object> values) {
        final List<Object> out = new ArrayList<>(values.size());
        for (final Object value : values) {
            out.add(value == null ? null : ValueComparisons.normalizeValueForDistinct(value));
        }
        return out;
    }

    /**
     * The rule the recorder answers to, row by row over two maps: each row read takes the first held row of its
     * content that no row read has taken.
     */
    private static long[] expected(final DynamicTable table, final List<Row> rows) {
        final List<List<Object>> image = new ArrayList<>();
        for (final Row row : rows) {
            image.add(normalized(row.getValues()));
        }
        final List<List<Object>> before = table.getRefreshImage() == null ? new ArrayList<List<Object>>()
            : table.getRefreshImage();
        table.partitions();
        final List<Long> beforePartitions = before.isEmpty() ? new ArrayList<Long>() : table.getImagePartitions();
        table.setRefreshImage(image);
        final Map<List<Object>, List<Integer>> held = new HashMap<>();
        for (int i = 0; i < before.size(); i++) {
            List<Integer> places = held.get(before.get(i));
            if (places == null) {
                places = new ArrayList<>();
                held.put(before.get(i), places);
            }
            places.add(Integer.valueOf(i));
        }
        final Map<List<Object>, Integer> taken = new HashMap<>();
        final int[] matched = new int[image.size()];
        final boolean[] kept = new boolean[before.size()];
        long inserted = 0;
        for (int r = 0; r < image.size(); r++) {
            final List<Integer> places = held.get(image.get(r));
            final Integer next = taken.get(image.get(r));
            final int at = next == null ? 0 : next.intValue();
            if (places != null && at < places.size()) {
                matched[r] = places.get(at).intValue();
                kept[matched[r]] = true;
                taken.put(image.get(r), Integer.valueOf(at + 1));
            } else {
                matched[r] = -1;
                inserted++;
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
        final List<Long> laid = new ArrayList<>();
        if (inserted == 0 && deleted == 0) {
            for (int r = 0; r < image.size(); r++) {
                laid.add(beforePartitions.get(matched[r]));
            }
            table.setImagePartitions(laid);
            return null;
        }
        final Long fresh = Long.valueOf(SnapshotSequence.mark());
        if (table.refreshesFull()) {
            for (int r = 0; r < image.size(); r++) {
                laid.add(fresh);
            }
            table.setImagePartitions(laid);
            return new long[] {image.size(), 0, before.size(), image.isEmpty() ? 0 : 1,
                new LinkedHashSet<Long>(beforePartitions).size()};
        }
        long copied = 0;
        for (int r = 0; r < image.size(); r++) {
            final Long was = matched[r] < 0 ? null : beforePartitions.get(matched[r]);
            if (was != null && !touched.contains(was)) {
                laid.add(was);
            } else {
                copied += was == null ? 0 : 1;
                laid.add(fresh);
            }
        }
        table.setImagePartitions(laid);
        return new long[] {inserted, copied, deleted, inserted + copied > 0 ? 1 : 0, touched.size()};
    }

    /** Which rows lie together: each row's partition as the place of the first row that lies in it. */
    private static List<Integer> lying(final DynamicTable table) {
        final List<Integer> out = new ArrayList<>();
        final Map<Long, Integer> first = new HashMap<>();
        final List<Long> partitions = table.getImagePartitions();
        for (int i = 0; partitions != null && i < partitions.size(); i++) {
            if (!first.containsKey(partitions.get(i))) {
                first.put(partitions.get(i), Integer.valueOf(i));
            }
            out.add(first.get(partitions.get(i)));
        }
        return out;
    }

    private static Row row(final Random random, final int keys) {
        final List<Object> values = new ArrayList<>();
        values.add(Long.valueOf(random.nextInt(keys)));
        values.add(random.nextInt(5) == 0 ? null : "n" + random.nextInt(3));
        values.add(random.nextInt(6) == 0 ? null : VariantValue.of(TEXTS[random.nextInt(TEXTS.length)]));
        return new Row(values);
    }

    private static List<Row> copies(final List<Row> rows) {
        final List<Row> out = new ArrayList<>();
        for (final Row row : rows) {
            final List<Object> values = new ArrayList<>();
            for (final Object value : row.getValues()) {
                // A refresh reads its values anew: a semi-structured one is another object of the same text.
                values.add(value instanceof VariantValue ? VariantValue.of(((VariantValue) value).text()) : value);
            }
            out.add(new Row(values));
        }
        return out;
    }

    private static void changeSome(final Random random, final List<Row> rows, final int keys) {
        final int changes = random.nextInt(6);
        for (int c = 0; c < changes; c++) {
            final int kind = random.nextInt(4);
            if (kind == 0 || rows.isEmpty()) {
                rows.add(random.nextInt(rows.size() + 1), row(random, keys));
            } else if (kind == 1) {
                rows.remove(random.nextInt(rows.size()));
            } else if (kind == 2) {
                rows.set(random.nextInt(rows.size()), row(random, keys));
            } else {
                rows.add(rows.remove(random.nextInt(rows.size())));
            }
        }
    }

    private static void assertRecordsAsTheRuleTells(final boolean full, final int keys, final long seed) {
        final Random random = new Random(seed);
        final DynamicTable recorded = table(full);
        final DynamicTable ruled = table(full);
        final List<Row> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            rows.add(row(random, keys));
        }
        for (int round = 0; round < 60; round++) {
            final List<Row> read = copies(rows);
            final long[] changed = DynamicTableRefreshRecorder.record(recorded, read, null);
            final long[] rule = expected(ruled, copies(rows));
            final String where = "seed " + seed + " round " + round;
            assertArrayEquals(rule, changed, where);
            assertEquals(lying(ruled), lying(recorded), where);
            assertEquals(ruled.partitions().size(), recorded.partitions().size(), where);
            assertEquals(rows.size(), recorded.getRefreshedRows(), where);
            // The refresh holds the rows as they were read, each value as it is spelled.
            final DynamicTableRefresh last = recorded.lastRefresh();
            assertEquals(rows.size(), last.size(), where);
            for (int r = 0; r < rows.size(); r++) {
                final List<Object> wanted = rows.get(r).getValues();
                final List<Object> held = last.rowAt(r);
                assertEquals(wanted.size(), held.size(), where);
                for (int c = 0; c < wanted.size(); c++) {
                    final Object value = wanted.get(c);
                    if (value instanceof VariantValue) {
                        assertEquals(((VariantValue) value).text(), ((VariantValue) held.get(c)).text(), where);
                    } else {
                        assertEquals(value, held.get(c), where);
                    }
                }
            }
            changeSome(random, rows, keys);
        }
    }

    @Test
    public void anIncrementalRefreshRecordsWhatMatchingEveryRowInOrderTells() {
        for (long seed = 1; seed <= 40; seed++) {
            // Few keys: many rows of one content; many keys: rows that differ.
            assertRecordsAsTheRuleTells(false, seed % 2 == 0 ? 4 : 400, seed);
        }
    }

    @Test
    public void aFullRefreshRecordsWhatMatchingEveryRowInOrderTells() {
        for (long seed = 1; seed <= 20; seed++) {
            assertRecordsAsTheRuleTells(true, seed % 2 == 0 ? 4 : 400, seed);
        }
    }

    @Test
    public void rowsThatDifferOnlyInASemiStructuredValueAreToldApart() {
        final DynamicTable recorded = table(false);
        final DynamicTable ruled = table(false);
        final List<Row> rows = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            rows.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(1),
                VariantValue.of("{\"n\":" + i + "}")))));
        }
        assertArrayEquals(expected(ruled, copies(rows)), DynamicTableRefreshRecorder.record(recorded, copies(rows),
            null));
        rows.remove(150);
        rows.remove(3);
        rows.add(40, new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(1), VariantValue.of("{\"n\":900}")))));
        rows.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(1), VariantValue.of("{\"n\":7}")))));
        final long[] changed = DynamicTableRefreshRecorder.record(recorded, copies(rows), null);
        assertArrayEquals(expected(ruled, copies(rows)), changed);
        assertArrayEquals(new long[] {2, 198, 2, 1, 1}, changed);
        assertEquals(lying(ruled), lying(recorded));
    }

    @Test
    public void aRowThatStayedIsKeptOnceAndARowSpelledAnotherWayIsKeptAsRead() {
        final DynamicTable table = table(false);
        final List<Row> first = new ArrayList<>();
        first.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(1), "a", VariantValue.of("{\"a\":1}")))));
        first.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(2), "b", new BigDecimal("1.0")))));
        first.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(3), "c", VariantValue.of("{\"a\":1}")))));
        first.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(4), "d", null))));
        DynamicTableRefreshRecorder.record(table, first, null);
        final DynamicTableRefresh before = table.lastRefresh();
        final List<Row> second = new ArrayList<>();
        second.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(0), "new", null))));
        second.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(1), "a", VariantValue.of("{\"a\":1}")))));
        second.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(2), "b", new BigDecimal("1.00")))));
        second.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(3), "c", VariantValue.of("{\"a\":1.0}")))));
        second.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(4), "d", null))));
        assertArrayEquals(new long[] {1, 0, 0, 1, 0}, DynamicTableRefreshRecorder.record(table, second, null));
        final DynamicTableRefresh after = table.lastRefresh();
        assertSame(before.rowAt(0), after.rowAt(1), "the same values: one list between the two refreshes");
        assertSame(before.rowAt(3), after.rowAt(4));
        // Equal as a refresh matches rows, and another spelling: the refresh keeps what it read.
        assertNotSame(before.rowAt(1), after.rowAt(2));
        assertEquals(new BigDecimal("1.00"), after.rowAt(2).get(2));
        assertEquals(new BigDecimal("1.0"), before.rowAt(1).get(2));
        assertNotSame(before.rowAt(2), after.rowAt(3));
        assertEquals("{\"a\":1.0}", ((VariantValue) after.rowAt(3).get(2)).text());
        assertEquals("{\"a\":1}", ((VariantValue) before.rowAt(2).get(2)).text());
    }

    @Test
    public void aRefreshThatReadsNothingHoldsTheRowsOfTheOneBefore() {
        final DynamicTable table = table(false);
        final List<Row> rows = new ArrayList<>();
        rows.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(1), "a"))));
        rows.add(new Row(new ArrayList<Object>(Arrays.asList(Long.valueOf(2), "b"))));
        DynamicTableRefreshRecorder.record(table, rows, null);
        final DynamicTableRefresh before = table.lastRefresh();
        final List<Long> lying = table.getImagePartitions();
        assertTrue(DynamicTableRefreshRecorder.inStep(table, before));
        DynamicTableRefreshRecorder.unchanged(table, before);
        final DynamicTableRefresh after = table.lastRefresh();
        assertNotSame(before, after);
        assertTrue(after.holdsRowsOf(before));
        assertTrue(after.getSequence() > before.getSequence());
        assertEquals(before.getRows(), after.getRows());
        assertEquals(lying, table.getImagePartitions());
        assertEquals(2, table.getRefreshes().size());
        assertNull(DynamicTableRefreshRecorder.record(table, copies(rows), null), "and the next read finds no change");
    }
}
