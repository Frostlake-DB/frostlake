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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rows handed out as the reader's own copies, each made when it is first read: the list reads and changes as a
 * list filled with the copies beforehand does, copies no row nothing read, never hands out a kept row itself, and
 * answers its chunks' statistics until it is changed.
 */
public class RowsCopiedOnReadTest {

    private static final int[] KEY = {1};

    /** {@code rows} kept rows whose key is the row's number over 1,000. */
    private static List<List<Object>> kept(final int rows) {
        final List<List<Object>> stored = new ArrayList<List<Object>>();
        for (int i = 0; i < rows; i++) {
            final List<Object> values = new ArrayList<Object>();
            values.add(Long.valueOf(i));
            values.add(Long.valueOf(i / 1000));
            stored.add(values);
        }
        return stored;
    }

    private static ChunkBoundsSource boundsOf(final List<List<Object>> stored) {
        return new ChunkBoundsSource() {
            @Override
            public ChunkBounds boundsOf(final int chunk, final int column) {
                final ChunkBoundsDraft draft = new ChunkBoundsDraft(column);
                final int end = Math.min(stored.size(), (chunk + 1) * ScannedRows.CHUNK_ROWS);
                for (int i = chunk * ScannedRows.CHUNK_ROWS; i < end; i++) {
                    draft.add(stored.get(i).get(column));
                }
                return draft.drawn();
            }
        };
    }

    private static RowsCopiedOnRead rows(final List<List<Object>> stored) {
        return new RowsCopiedOnRead(stored, boundsOf(stored), KEY);
    }

    @Test
    public void aRowIsCopiedWhenItIsFirstReadAndIsThatCopyEverAfter() {
        final List<List<Object>> stored = kept(2500);
        final RowsCopiedOnRead rows = rows(stored);
        final long before = RowsCopiedOnRead.rowsCopied();
        assertEquals(2500, rows.size());
        assertFalse(rows.isEmpty());
        assertEquals(0, rows.copied(), "asking how many there are copies none");
        final Row row = rows.get(1234);
        assertEquals(stored.get(1234), row.getValues());
        assertNotSame(stored.get(1234), row.getValues(), "the reader's own values");
        assertSame(row, rows.get(1234));
        assertEquals(1, rows.copied());
        row.setValue(1, "changed by the reader");
        assertEquals(Long.valueOf(1), stored.get(1234).get(1), "the kept row is as it was");
        int seen = 0;
        for (final Row each : rows) {
            seen += each.size();
        }
        assertEquals(5000, seen);
        assertEquals(2500, rows.copied());
        assertEquals(2500L, RowsCopiedOnRead.rowsCopied() - before);
        assertSame(row, rows.get(1234));
        assertSame(row, new ArrayList<Row>(rows).get(1234));
    }

    @Test
    public void itAnswersItsChunksStatisticsUntilItIsChanged() {
        RowsCopiedOnRead rows = rows(kept(2500));
        assertEquals(3, rows.chunks());
        assertTrue(rows.describes(1));
        assertFalse(rows.describes(0));
        assertEquals(Long.valueOf(0), rows.bounds(0, 1).least());
        assertEquals(Long.valueOf(1), rows.bounds(0, 1).greatest());
        assertTrue(rows.bounds(2, 1).isOneValue());
        assertNull(rows.bounds(3, 1));
        assertNull(rows.bounds(-1, 1));
        assertNull(rows.bounds(0, 0));
        assertEquals(0, rows.copied(), "the statistics are the kept rows': none was copied for them");

        rows.set(5, rows.get(6));
        assertNull(rows.bounds(0, 1), "a row replaced");
        assertEquals(2500, rows.copied(), "from the first change on the list holds every row");

        rows = rows(kept(2500));
        rows.add(rows.get(0));
        assertNull(rows.bounds(0, 1), "a row added");
        assertEquals(2501, rows.size());

        rows = rows(kept(2500));
        rows.remove(7);
        assertNull(rows.bounds(0, 1), "a row removed");

        rows = rows(kept(2500));
        rows.sort(new Comparator<Row>() {
            @Override
            public int compare(final Row left, final Row right) {
                return ((Long) right.getValue(0)).compareTo((Long) left.getValue(0));
            }
        });
        assertNull(rows.bounds(0, 1), "the rows sorted");
        assertEquals(Long.valueOf(2499), rows.get(0).getValue(0));

        rows = rows(kept(2500));
        rows.subList(0, 3).clear();
        assertNull(rows.bounds(0, 1), "rows removed through a view");
        assertEquals(2497, rows.size());

        rows = rows(kept(2500));
        final Iterator<Row> each = rows.iterator();
        each.next();
        each.remove();
        assertNull(rows.bounds(0, 1), "a row removed by an iterator");

        rows = rows(kept(2500));
        rows.clear();
        assertTrue(rows.isEmpty());
        assertEquals(0, rows.chunks());
        assertNotNull(rows.toArray());
    }

    @Test
    public void itReadsAndChangesAsAListOfTheCopiesDoes() {
        final Random random = new Random(9);
        for (int round = 0; round < 60; round++) {
            final List<List<Object>> stored = kept(1 + random.nextInt(60));
            final RowsCopiedOnRead rows = rows(stored);
            final List<String> model = new ArrayList<String>();
            for (final List<Object> values : stored) {
                model.add(String.valueOf(values));
            }
            for (int step = 0; step < 40; step++) {
                final int kind = random.nextInt(9);
                final int size = model.size();
                if (kind == 0 && size > 0) {
                    final int at = random.nextInt(size);
                    assertEquals(model.get(at), String.valueOf(rows.get(at).getValues()));
                } else if (kind == 1) {
                    final Row added = new Row(Long.valueOf(-step), "added");
                    final int at = random.nextInt(size + 1);
                    rows.add(at, added);
                    model.add(at, String.valueOf(added.getValues()));
                } else if (kind == 2 && size > 0) {
                    final int at = random.nextInt(size);
                    assertEquals(model.remove(at), String.valueOf(rows.remove(at).getValues()));
                } else if (kind == 3 && size > 1) {
                    final int from = random.nextInt(size);
                    final int to = random.nextInt(size);
                    Collections.swap(rows, from, to);
                    Collections.swap(model, from, to);
                } else if (kind == 4 && size > 2) {
                    final int from = random.nextInt(size - 1);
                    final int to = from + 1 + random.nextInt(size - from - 1);
                    final List<String> part = new ArrayList<String>();
                    for (final Row row : rows.subList(from, to)) {
                        part.add(String.valueOf(row.getValues()));
                    }
                    assertEquals(model.subList(from, to), part);
                } else if (kind == 5 && step % 7 == 0) {
                    Collections.reverse(rows);
                    Collections.reverse(model);
                } else if (kind == 6 && size > 0) {
                    final Row replacement = new Row(Long.valueOf(step), "set");
                    final int at = random.nextInt(size);
                    assertEquals(model.set(at, String.valueOf(replacement.getValues())),
                        String.valueOf(rows.set(at, replacement).getValues()));
                } else if (kind == 7) {
                    assertEquals(size, rows.size());
                    assertEquals(size == 0, rows.isEmpty());
                }
            }
            final List<String> read = new ArrayList<String>();
            for (final Row row : rows) {
                read.add(String.valueOf(row.getValues()));
            }
            assertEquals(model, read, "round " + round);
        }
    }
}
