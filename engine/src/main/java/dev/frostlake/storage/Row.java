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

import java.util.Arrays;
import java.util.List;

/**
 * One row's values, by position. The values are held in a plain array, as a stored row is kept for as long as its
 * table holds it and a table may hold many: {@link #getValues()} is a fixed-size view of it, through which a value
 * may be replaced but none added or removed.
 */
public class Row {

    private final Object[] values;

    public Row(final List<Object> values) {
        this.values = values.toArray();
    }

    public Row(final Object... values) {
        this.values = values.clone();
    }

    private Row(final Object[] values, final boolean adopt) {
        this.values = adopt ? values : values.clone();
    }

    /**
     * A row of these values. The list is left to the row: the caller changes it no more.
     *
     * @param values the values
     * @return the row
     */
    public static Row of(final List<Object> values) {
        return new Row(values.toArray(), true);
    }

    /**
     * Another row of the same values, which are not copied: what a relation that reads one row twice holds for the
     * second time, so that what a statement knows of a row by its identity is known of each.
     *
     * @return the row
     */
    public Row again() {
        return new Row(values, true);
    }

    /** The values, as a fixed-size view: a value may be replaced through it, none added or removed. */
    public List<Object> getValues() {
        return Arrays.asList(values);
    }

    public Object getValue(final int index) {
        return values[index];
    }

    public void setValue(final int index, final Object value) {
        values[index] = value;
    }

    public int size() {
        return values.length;
    }

    @Override
    public String toString() {
        return Arrays.toString(values);
    }

    @Override
    public boolean equals(final Object obj) {
        if (this == obj) return true;
        if (obj == null || getClass() != obj.getClass()) return false;
        final Row row = (Row) obj;
        return Arrays.equals(values, row.values);
    }

    @Override
    public int hashCode() {
        // As the hash of the one-element array holding the value list, so rows hash as they always have.
        return 31 + Arrays.hashCode(values);
    }

    public Row copy() {
        return new Row(values, false);
    }
}
