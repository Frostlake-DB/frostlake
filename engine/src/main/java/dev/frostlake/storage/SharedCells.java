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

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * One object for the equal values the rows written to a table hold in a column: a small table per column of the
 * values written lately, through which every row passes as it is stored. A row whose cell equals a value the
 * table holds is stored with that value's object in the cell, so a column of a few distinct timestamps or texts
 * keeps a few objects where it kept one for every row, and a reader that compares the column row after row reads
 * the same few objects.
 *
 * <p>Only values of a plain kind are shared - a text of at most {@link #LONGEST} characters, a number, a date or a
 * time: two equal values of one such class stand for each other wherever they are read. A value of any other kind
 * is stored as the object it is. A row is never changed: where a cell takes another object, the row stored is a
 * copy.
 *
 * <p>Nothing here finds a row: the table maps a value to a value. It holds at most {@link #MOST} values a column,
 * a later value taking the place of an earlier one, and a column whose values seldom repeat is left alone for a
 * while after each trial.
 */
public final class SharedCells {

    /** The longest text that is shared. */
    static final int LONGEST = 64;
    /** The most values kept of a column. */
    static final int MOST = 4096;
    private static final int FEWEST = 64;
    /** The values a column that showed no repeat in its first table is tried with once more. */
    private static final int ROUND = 1024;
    /** How many values of a column are looked up before it is judged. */
    private static final int TRIAL = 1024;
    /** How many values a column whose values seldom repeat is left alone for. */
    private static final int REST = 1 << 16;

    private Object[][] kept = new Object[0][];
    private int[] asked = new int[0];
    private int[] found = new int[0];
    private int[] resting = new int[0];
    private long shared;

    /**
     * A row as it is to be stored.
     *
     * @param row the row, which is left as it is
     * @return the row itself where no cell takes another object, or else a copy holding the shared values
     */
    public synchronized Row shared(final Row row) {
        Row stored = row;
        final int width = row.size();
        for (int i = 0; i < width; i++) {
            final Object value = row.getValue(i);
            final Object one = shared(i, value);
            if (one != value) {
                if (stored == row) {
                    stored = row.copy();
                }
                stored.setValue(i, one);
            }
        }
        return stored;
    }

    /**
     * A row kept as a list of its values, as it is to be kept.
     *
     * @param values the row, which is left as it is
     * @param from   the number of the first cell's column: rows of two kinds kept side by side share one table
     *               under columns of their own
     * @return the list itself where no cell takes another object, or else a new list holding the shared values
     */
    public synchronized List<Object> shared(final List<Object> values, final int from) {
        List<Object> stored = values;
        final int width = values.size();
        for (int i = 0; i < width; i++) {
            final Object value = values.get(i);
            final Object one = shared(from + i, value);
            if (one != value) {
                if (stored == values) {
                    stored = new ArrayList<Object>(values);
                }
                stored.set(i, one);
            }
        }
        return stored;
    }

    /** How many cells were stored with the object of an equal value written before. */
    public synchronized long sharedCells() {
        return shared;
    }

    private Object shared(final int column, final Object value) {
        if (value == null || !isShareable(value)) {
            return value;
        }
        if (column >= kept.length) {
            grow(column + 1);
        }
        if (resting[column] > 0) {
            resting[column]--;
            return value;
        }
        Object[] slots = kept[column];
        if (slots == null) {
            slots = new Object[FEWEST];
            kept[column] = slots;
        }
        final int hash = mixed(value.hashCode());
        final int mask = slots.length - 1;
        final int near = hash & mask;
        final int far = hash >>> 16 & mask;
        if (slots[near] == value || slots[far] == value) {
            // The object the table holds, come again - a row's cell and its twin's: nothing to judge the column by.
            return value;
        }
        Object one = value;
        boolean isFound = true;
        if (isSame(slots[near], value)) {
            one = slots[near];
        } else if (isSame(slots[far], value)) {
            one = slots[far];
        } else if (slots[near] != null && slots[far] == null) {
            slots[far] = value;
            isFound = false;
        } else {
            // Its two places are taken, or the first is free: it takes the first.
            slots[near] = value;
            isFound = false;
        }
        if (one != value) {
            shared++;
        }
        if (isFound) {
            found[column]++;
        }
        if (++asked[column] >= Math.max(TRIAL, slots.length * 4)) {
            judge(column);
        }
        return one;
    }

    /** A hash whose every bit follows every bit of the value's: whole seconds and round numbers differ high up. */
    private static int mixed(final int hash) {
        int mixed = hash;
        mixed ^= mixed >>> 16;
        mixed *= 0x85EBCA6B;
        mixed ^= mixed >>> 13;
        mixed *= 0xC2B2AE35;
        mixed ^= mixed >>> 16;
        return mixed;
    }

    private static boolean isSame(final Object held, final Object value) {
        return held == value || held != null && held.getClass() == value.getClass() && held.equals(value);
    }

    /**
     * After a trial: a column whose values overflow its table gets a wider one; a column none of whose values came
     * twice is tried once more in a table that holds a longer round of values, and rests if none comes twice
     * there either; and so does a column whose values seldom repeat even in the widest table.
     */
    private void judge(final int column) {
        final int hits = found[column];
        final int lookups = asked[column];
        final int width = kept[column].length;
        asked[column] = 0;
        found[column] = 0;
        if (hits >= lookups - lookups / 8) {
            return;
        }
        if (hits == 0 && width < ROUND) {
            kept[column] = new Object[ROUND];
        } else if (hits > 0 && width < MOST) {
            kept[column] = new Object[width * 4];
        } else if (hits < lookups / 8) {
            resting[column] = REST;
            kept[column] = null;
        }
    }

    private void grow(final int columns) {
        kept = Arrays.copyOf(kept, columns);
        asked = Arrays.copyOf(asked, columns);
        found = Arrays.copyOf(found, columns);
        resting = Arrays.copyOf(resting, columns);
    }

    /**
     * Whether equal values of this value's class stand for each other wherever they are read, and the value is
     * not one the runtime keeps a single object of already.
     */
    private static boolean isShareable(final Object value) {
        final Class<?> kind = value.getClass();
        if (kind == String.class) {
            return ((String) value).length() <= LONGEST;
        }
        return kind == Long.class || kind == LocalDateTime.class || kind == BigDecimal.class
            || kind == LocalDate.class || kind == LocalTime.class || kind == Integer.class || kind == Double.class
            || kind == OffsetDateTime.class || kind == ZonedDateTime.class || kind == Instant.class;
    }
}
