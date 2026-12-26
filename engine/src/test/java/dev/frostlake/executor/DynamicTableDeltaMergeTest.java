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
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A refresh computed from the rows that go and the rows that come leaves what a refresh computed from every row
 * leaves: the same rows, the same statistics and each row in the same micro-partition, where rows are alike in every
 * value as where each is its own.
 */
public class DynamicTableDeltaMergeTest {

    private static final String[] TEXTS = {"{\"a\":1}", "{\"a\":1.0}", "{\"a\":2}", "{\"b\":[1,2]}",
        "{\"a\":1,\"b\":2}", "{\"b\":2,\"a\":1}"};

    private static DynamicTable table() {
        final DynamicTable table = new DynamicTable("T", "SELECT 1", "1 minute", "WH");
        table.setRefreshMode(RefreshMode.INCREMENTAL);
        return table;
    }

    private static List<Object> row(final Random random, final int distinct, final boolean documents) {
        final int n = random.nextInt(distinct);
        final List<Object> values = new ArrayList<>();
        values.add(Long.valueOf(n));
        values.add(n % 3 == 0 ? null : "v" + n % 5);
        values.add(random.nextBoolean() ? new BigDecimal("1.5") : new BigDecimal("1.50"));
        if (documents) {
            values.add(VariantValue.of(TEXTS[n % TEXTS.length]));
        }
        return values;
    }

    private static int[] hashes(final DynamicTable table) {
        final List<List<Object>> image = table.getRefreshImage();
        final int[] hashes = new int[image.size()];
        for (int i = 0; i < hashes.length; i++) {
            hashes[i] = DynamicTableRefreshRecorder.plainHash(image.get(i));
        }
        return hashes;
    }

    private static byte[] record(final DynamicTableRefreshComputed computed) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            DynamicTableChangeRecord.write(computed, bytes);
        } catch (final IOException unwritten) {
            throw new UncheckedIOException(unwritten);
        }
        return bytes.toByteArray();
    }

    /**
     * The record a write-ahead log keeps of a refresh by change, told run by run, is byte for byte the one told of
     * the same rows one by one, but for the mark that says which it is.
     */
    private static void assertRecordTellsWhatEveryRowTells(final DynamicTableRefreshComputed byChange,
                                                           final int[] removed, final int[] addedAt,
                                                           final String where) {
        final DynamicTableRefreshComputed oneByOne = new DynamicTableRefreshComputed(byChange.before, byChange.values,
            byChange.ids, byChange.image, new ArrayList<Long>(byChange.laid), byChange.changed, null, null);
        oneByOne.heldPartitions = new ArrayList<Long>(byChange.heldPartitions);
        oneByOne.matched = new int[byChange.values.size()];
        Arrays.fill(oneByOne.matched, -1);
        int old = 0;
        int r = 0;
        for (int place = 0; place < oneByOne.matched.length; place++) {
            if (Arrays.binarySearch(addedAt, place) >= 0) {
                continue;
            }
            while (r < removed.length && removed[r] == old) {
                r++;
                old++;
            }
            oneByOne.matched[place] = old++;
        }
        final byte[] expected = record(oneByOne);
        // After the two counts, whether the rows changed and the five numbers of what did.
        expected[2 * Integer.BYTES + 1 + (byChange.changed == null ? 0 : byChange.changed.length * Long.BYTES)] = 1;
        assertArrayEquals(expected, record(byChange), where);
    }

    /**
     * Rounds of rows drawn from a seed going and coming: each round is computed both ways from the same table, the
     * two are compared, and the one computed from the change is published for the next round to start from.
     */
    private static void rounds(final long seed, final int distinct, final boolean documents, final boolean known) {
        final Random random = new Random(seed);
        final DynamicTable table = table();
        final List<Row> first = new ArrayList<>();
        final List<JoinedViewRow> firstKnown = known ? new ArrayList<JoinedViewRow>() : null;
        long nextId = 0;
        for (int i = 0; i < 30; i++) {
            final Row row = new Row(row(random, distinct, documents));
            first.add(row);
            if (known) {
                firstKnown.add(new JoinedViewRow("id" + nextId++, row));
            }
        }
        DynamicTableRefreshRecorder.record(table, first, firstKnown);
        int[] hashes = hashes(table);
        for (int round = 0; round < 40; round++) {
            final DynamicTableRefresh last = table.lastRefresh();
            final int held = last.size();
            // The rows that go, then the rows that come, at places of the rows as they will stand.
            final List<Integer> gone = new ArrayList<>();
            for (int place = 0; place < held; place++) {
                if (random.nextInt(6) == 0) {
                    gone.add(Integer.valueOf(place));
                }
            }
            final int coming = random.nextInt(5);
            final int count = held - gone.size() + coming;
            final List<Integer> places = new ArrayList<>();
            while (places.size() < coming) {
                final Integer place = Integer.valueOf(random.nextInt(count));
                if (!places.contains(place)) {
                    places.add(place);
                }
            }
            final int[] removed = new int[gone.size()];
            for (int i = 0; i < removed.length; i++) {
                removed[i] = gone.get(i).intValue();
            }
            final int[] addedAt = new int[coming];
            for (int i = 0; i < coming; i++) {
                addedAt[i] = places.get(i).intValue();
            }
            Arrays.sort(addedAt);
            final List<List<Object>> addedValues = new ArrayList<>();
            final List<String> addedIds = known ? new ArrayList<String>() : null;
            for (int i = 0; i < coming; i++) {
                addedValues.add(row(random, distinct, documents));
                if (known) {
                    addedIds.add("id" + nextId++);
                }
            }
            // The rows as the query would answer them whole.
            final List<Row> whole = new ArrayList<>();
            final List<JoinedViewRow> wholeKnown = known ? new ArrayList<JoinedViewRow>() : null;
            int a = 0;
            int g = 0;
            for (int place = 0; place <= held; place++) {
                while (a < coming && addedAt[a] == whole.size()) {
                    whole.add(new Row(new ArrayList<>(addedValues.get(a))));
                    if (known) {
                        wholeKnown.add(new JoinedViewRow(addedIds.get(a), whole.get(whole.size() - 1)));
                    }
                    a++;
                }
                if (place == held) {
                    break;
                }
                if (g < removed.length && removed[g] == place) {
                    g++;
                    continue;
                }
                whole.add(new Row(new ArrayList<>(last.rowAt(place))));
                if (known) {
                    wholeKnown.add(new JoinedViewRow(last.rowIdAt(place), whole.get(whole.size() - 1)));
                }
            }
            final String where = "seed " + seed + ", round " + round;
            final DynamicTableRefreshComputed byChange = DynamicTableDeltaMerge.merge(table, hashes, removed, addedAt,
                addedValues, addedIds);
            final DynamicTableRefreshComputed byQuery = DynamicTableRefreshRecorder.diff(table, whole, wholeKnown);
            assertNull(DynamicTableDeltaVerifier.difference(byChange, byQuery), where);
            assertRecordTellsWhatEveryRowTells(byChange, removed, addedAt, where);
            // A row that stays is the list the refresh before held.
            int kept = 0;
            g = 0;
            a = 0;
            for (int place = 0; place < held; place++) {
                while (a < coming && addedAt[a] == kept) {
                    a++;
                    kept++;
                }
                if (g < removed.length && removed[g] == place) {
                    g++;
                    continue;
                }
                assertSame(last.rowAt(place), byChange.values.get(kept++), where);
            }
            DynamicTableRefreshRecorder.publish(table, byChange);
            assertEquals(count, table.lastRefresh().size(), where);
            assertNotNull(table.lastRefresh().changeSince(last), where);
            assertEquals(removed.length, table.lastRefresh().changeSince(last).removed().length, where);
            hashes = byChange.hashes;
            assertEquals(Arrays.toString(hashes(table)), Arrays.toString(hashes), where);
        }
    }

    @Test
    public void rowsThatAreEachTheirOwn() {
        for (long seed = 1; seed <= 20; seed++) {
            rounds(seed, 100_000, false, false);
        }
    }

    @Test
    public void rowsAlikeInEveryValue() {
        for (long seed = 1; seed <= 40; seed++) {
            rounds(seed, 4, false, false);
            rounds(seed, 9, false, false);
        }
    }

    @Test
    public void rowsThatHoldDocuments() {
        for (long seed = 1; seed <= 20; seed++) {
            rounds(seed, 7, true, false);
        }
    }

    @Test
    public void rowsKnownByAnIdentity() {
        for (long seed = 1; seed <= 20; seed++) {
            rounds(seed, 5, false, true);
            rounds(seed, 12, true, true);
        }
    }
}
