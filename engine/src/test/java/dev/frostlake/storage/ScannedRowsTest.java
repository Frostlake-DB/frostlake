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

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A scan's rows answer the statistics of the chunks they stand in for as long as the list is the rows that were
 * scanned, and no longer: any change of the list, by whatever way a list offers, ends it. And what a chunk's
 * statistics say of its values: their least and greatest where they have an order here, whether one is NULL,
 * whether all are one value.
 */
public class ScannedRowsTest {

    private static final int[] KEY = {1};

    /** A table's rows as a scan hands them over: {@code rows} rows whose key is the row's number over 1,000. */
    private static ScannedRows scanned(final int rows) {
        final TrackedList<Row> live = new TrackedList<Row>();
        for (int i = 0; i < rows; i++) {
            live.add(new Row(Long.valueOf(i), Long.valueOf(i / 1000), "v" + i % 3));
        }
        final ChunkedList<Row> taken = ChunkedList.of(live, null, live.takeChangedFrom());
        return new ScannedRows(live).describedBy(taken, taken.size(), KEY);
    }

    private static String bounds(final ChunkBounds bounds) {
        return bounds == null ? "none" : bounds.kind() + " " + bounds.least() + ".." + bounds.greatest()
            + (bounds.holdsNull() ? " null" : "") + (bounds.isOneValue() ? " one" : "");
    }

    private static String drawn(final Object... values) {
        final ChunkBoundsDraft draft = new ChunkBoundsDraft(0);
        for (final Object value : values) {
            draft.add(value);
        }
        return bounds(draft.drawn());
    }

    @Test
    public void theRowsAsScannedKnowEachChunksBounds() {
        final ScannedRows rows = scanned(2500);
        assertEquals(3, rows.chunks());
        assertEquals("NUMBER 0..1", bounds(rows.bounds(0, 1)));
        assertEquals("NUMBER 1..2", bounds(rows.bounds(1, 1)));
        assertEquals("NUMBER 2..2 one", bounds(rows.bounds(2, 1)));
        assertSame(rows.bounds(1, 1), rows.bounds(1, 1), "drawn once and kept with the chunk");
        // Reading the list changes nothing.
        int seen = 0;
        for (final Row row : rows) {
            seen += row.size() > 0 ? 1 : 0;
        }
        assertEquals(2500, seen);
        assertEquals(2500, new ArrayList<Row>(rows).size());
        assertNotNull(rows.get(7));
        assertTrue(rows.contains(rows.get(2499)));
        assertEquals("NUMBER 0..1", bounds(rows.bounds(0, 1)));
    }

    @Test
    public void noStatisticsOfAColumnThatIsNoKeyOfAChunkPastTheRowsOrOfRowsNotDescribed() {
        final ScannedRows rows = scanned(2500);
        assertNull(rows.bounds(0, 0));
        assertNull(rows.bounds(0, 2));
        assertNull(rows.bounds(3, 1));
        assertNull(rows.bounds(-1, 1));
        assertFalse(rows.describes(0));
        assertTrue(rows.describes(1));
        final ScannedRows plain = new ScannedRows(rows);
        assertNull(plain.bounds(0, 1), "a list nothing described");
        assertEquals(0, new ScannedRows(4).chunks());
    }

    @Test
    public void rowsWrittenAfterTheChunksWereTakenHaveNone() {
        final TrackedList<Row> live = new TrackedList<Row>();
        for (int i = 0; i < 2048; i++) {
            live.add(new Row(Long.valueOf(i), Long.valueOf(i / 1000)));
        }
        final ChunkedList<Row> taken = ChunkedList.of(live, null, live.takeChangedFrom());
        live.add(new Row(Long.valueOf(2048), Long.valueOf(9)));
        final ScannedRows rows = new ScannedRows(live).describedBy(taken, taken.size(), KEY);
        assertEquals(3, rows.chunks());
        assertEquals("NUMBER 1..2", bounds(rows.bounds(1, 1)));
        assertNull(rows.bounds(2, 1));
    }

    @Test
    public void anyChangeOfTheListEndsItsStatistics() {
        ScannedRows rows = scanned(2500);
        rows.add(rows.get(0));
        assertNull(rows.bounds(0, 1), "a row added");

        rows = scanned(2500);
        rows.remove(2499);
        assertNull(rows.bounds(0, 1), "a row removed");

        rows = scanned(2500);
        rows.set(5, rows.get(6));
        assertNull(rows.bounds(0, 1), "a row replaced");

        rows = scanned(2500);
        rows.sort(new Comparator<Row>() {
            @Override
            public int compare(final Row left, final Row right) {
                return ((Long) right.getValue(0)).compareTo((Long) left.getValue(0));
            }
        });
        assertNull(rows.bounds(0, 1), "the rows sorted");

        rows = scanned(2500);
        Collections.swap(rows, 0, 2499);
        assertNull(rows.bounds(0, 1), "two rows swapped");

        rows = scanned(2500);
        Collections.reverse(rows);
        assertNull(rows.bounds(0, 1), "the rows reversed");

        rows = scanned(2500);
        final Iterator<Row> each = rows.iterator();
        each.next();
        each.remove();
        assertNull(rows.bounds(0, 1), "a row removed by an iterator");

        rows = scanned(2500);
        final ListIterator<Row> at = rows.listIterator(10);
        final Row moved = at.next();
        at.next();
        at.set(moved);
        assertNull(rows.bounds(0, 1), "a row replaced by an iterator");

        rows = scanned(2500);
        final List<Row> view = rows.subList(0, 10);
        assertEquals(10, view.size());
        assertNull(rows.bounds(0, 1), "a view of the list handed out, which writes through to it");

        rows = scanned(2500);
        rows.addAll(new ArrayList<Row>(rows.subList(0, 0)));
        rows.clear();
        assertNull(rows.bounds(0, 1), "the list emptied");

        rows = scanned(2500);
        rows.removeAll(Collections.singletonList(rows.get(3)));
        assertNull(rows.bounds(0, 1), "rows removed by value");

        rows = scanned(2500);
        rows.trimToSize();
        rows.ensureCapacity(10);
        assertFalse(rows.isEmpty());
    }

    @Test
    public void aChunksBoundsAreItsLeastAndGreatestValueWhereTheValuesHaveAnOrder() {
        assertEquals("TEXT a..c", drawn("b", "a", "c", "b"));
        assertEquals("TEXT A..a", drawn("a", "A"), "texts order as they compare, an upper-case letter first");
        assertEquals("TEXT x..x one", drawn("x", new String("x")));
        assertEquals("TEXT a..b null", drawn("b", null, "a"));
        assertEquals("NUMBER -3..12", drawn(Long.valueOf(5), Long.valueOf(-3), Integer.valueOf(12)));
        assertEquals("NUMBER 1.5..10", drawn(Long.valueOf(10), new BigDecimal("1.5"), new BigDecimal("2.25")));
        assertEquals("NUMBER 2..2", drawn(Long.valueOf(2), new BigDecimal("2.00")),
            "equal numbers of two carriers are two values, bounded by either");
        assertEquals("NUMBER 7..7 one", drawn(Long.valueOf(7), Long.valueOf(7)));
    }

    @Test
    public void valuesOfNoOrderHereOrOfSeveralKindsHaveBoundsOnlyWhereTheyAreOneValue() {
        final LocalDate day = LocalDate.of(2024, 2, 29);
        assertEquals("DATE 2024-02-29..2024-02-29 one", drawn(day, LocalDate.of(2024, 2, 29)));
        assertEquals("DATE 2024-02-29..2024-03-01", drawn(LocalDate.of(2024, 3, 1), day));
        assertEquals("TIMESTAMP 2024-02-29T00:00..2024-03-01T00:00",
            drawn(day.atStartOfDay(), LocalDate.of(2024, 3, 1).atStartOfDay()));
        assertEquals("OTHER null..null", drawn(day, LocalDate.of(10000, 1, 1)), "a year of five digits compares as text");
        assertEquals("OTHER null..null", drawn(day, day.atStartOfDay()));
        assertEquals("OTHER null..null", drawn("a", Long.valueOf(1)));
        assertEquals("OTHER null..null", drawn(Long.valueOf(1), "a", "a"));
        assertEquals("OTHER null..null", drawn(Double.valueOf(1.0), Double.valueOf(2.0)));
        assertEquals("OTHER 1.0..1.0 one", drawn(Double.valueOf(1.0), Double.valueOf(1.0)));
        assertEquals("OTHER null..null", drawn(Double.valueOf(0.0), Double.valueOf(-0.0)),
            "a zero and a negative zero are two values");
        assertEquals("OTHER true..true one", drawn(Boolean.TRUE, Boolean.TRUE));
        final Object document = new Object();
        assertEquals("OTHER null..null", drawn(new Object(), new Object()));
        assertTrue(drawn(document, document).endsWith(" one"), "the very same object in every row is one value");
    }

    @Test
    public void nullsAreToldAndAChunkOfNothingButNullIsOneValue() {
        assertEquals("NONE null..null null one", drawn(null, null, null));
        assertEquals("NONE null..null", drawn());
        assertEquals("TEXT a..a null", drawn("a", null), "a value and a NULL are not one value");
        assertEquals("OTHER null..null null", drawn(Boolean.TRUE, null, Boolean.FALSE));
    }

    @Test
    public void theBoundsOfAScansColumnToldByItsChunksAreTheBoundsOfItsRows() {
        final java.util.Random random = new java.util.Random(11);
        final Object[] numbers = {Long.valueOf(4), new BigDecimal("4.0"), Long.valueOf(-2), new BigDecimal("-2.00"),
            Integer.valueOf(9), new BigDecimal("9.5"), Long.valueOf(0)};
        final Object[] texts = {"b", "a", "B", "", "zz", "a"};
        final Object[] mixed = {"b", Long.valueOf(1), LocalDate.of(2024, 1, 1), Double.valueOf(2.5), null};
        for (int round = 0; round < 300; round++) {
            final Object[] pool = round % 3 == 0 ? numbers : round % 3 == 1 ? texts : mixed;
            final boolean nulls = round % 7 == 0;
            final TrackedList<Row> live = new TrackedList<Row>();
            final int size = round % 11 == 0 ? 0 : 1 + random.nextInt(2600);
            Object held = pool[0];
            for (int i = 0; i < size; i++) {
                if (random.nextInt(40) == 0) {
                    held = nulls && random.nextInt(3) == 0 ? null : pool[random.nextInt(pool.length)];
                }
                live.add(new Row(Long.valueOf(i), held));
            }
            final ChunkedList<Row> taken = ChunkedList.of(live, null, live.takeChangedFrom());
            final ScannedRows scanned = new ScannedRows(live).describedBy(taken, taken.size(), KEY);
            final List<Object> read = TableStorage.boundsOf(new ArrayList<Row>(live), 1);
            final List<Object> told = TableStorage.boundsOf(scanned, 1);
            assertEquals(read.size(), told.size(), "round " + round);
            for (int i = 0; i < read.size(); i++) {
                assertSame(read.get(i), told.get(i), "round " + round + ", bound " + i);
            }
        }
    }
}
