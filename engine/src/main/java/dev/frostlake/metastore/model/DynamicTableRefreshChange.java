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

/**
 * What one refresh of a dynamic table changed in the rows of the refresh before it: the places of the rows that
 * went and of the rows that came. Every other row is the same row in both, and those rows stand in the same order
 * in both. A dynamic table that reads the table applies the change to its own rows instead of reading the table
 * whole.
 */
public final class DynamicTableRefreshChange {

    private final long since;
    private final int[] removed;
    private final int[] added;

    DynamicTableRefreshChange(final long since, final int[] removed, final int[] added) {
        this.since = since;
        this.removed = removed;
        this.added = added;
    }

    /** The number of the list of rows the change starts from (see {@link DynamicTableRefresh#rowsVersion()}). */
    long since() {
        return since;
    }

    /** The places, in the rows the change starts from and rising, of the rows that went. */
    public int[] removed() {
        return removed;
    }

    /** The places, in the rows the change leads to and rising, of the rows that came. */
    public int[] added() {
        return added;
    }
}
