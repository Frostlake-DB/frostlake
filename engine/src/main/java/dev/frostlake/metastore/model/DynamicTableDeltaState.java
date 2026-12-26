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

import dev.frostlake.storage.TableRowsState;

import java.util.Map;

/**
 * What a dynamic table keeps between two refreshes so that the next one may follow the change of its input instead
 * of reading its query whole: the input's rows as the last refresh read them - a table's lists of rows, which share
 * every row with the table, or a dynamic table's refresh - and, once a refresh by change has run, where the rows
 * each input row answered stand among the table's own. Kept in memory alone: an engine that starts again refreshes
 * each table by its query once, but for a table whose last refresh its write-ahead log put back.
 */
public final class DynamicTableDeltaState {

    private final TableRowsState tableRead;
    private final DynamicTableRefresh upstreamRead;
    private final long rowsVersion;
    private final String session;
    private final int[] firstRows;
    private final int[] hashes;
    private final Map<Object, long[]> keyRows;

    /**
     * @param tableRead    the rows of the table the query reads as the last refresh read them, or null
     * @param upstreamRead the refresh of the dynamic table the query reads that the last refresh read, or null
     * @param rowsVersion  the number of the list of rows the last refresh left
     *                     (see {@link DynamicTableRefresh#rowsVersion()})
     * @param session      the session parameters the last refresh ran under
     * @param firstRows    for each input row, in the input's order, where the first of the rows it answered stands
     *                     among the table's rows, and after the last the count of them; null until they are mapped
     * @param hashes       a hash of each of the table's rows, in their order; null until they are mapped
     * @param keyRows      for a query that keeps one row of each key, the identities of each key's input rows,
     *                     rising; null for any other and until they are mapped
     */
    public DynamicTableDeltaState(final TableRowsState tableRead, final DynamicTableRefresh upstreamRead,
                                  final long rowsVersion, final String session, final int[] firstRows,
                                  final int[] hashes, final Map<Object, long[]> keyRows) {
        this.tableRead = tableRead;
        this.upstreamRead = upstreamRead;
        this.rowsVersion = rowsVersion;
        this.session = session;
        this.firstRows = firstRows;
        this.hashes = hashes;
        this.keyRows = keyRows;
    }

    /** The rows of the table the query reads as the last refresh read them, or null. */
    public TableRowsState tableRead() {
        return tableRead;
    }

    /** The refresh of the dynamic table the query reads that the last refresh read, or null. */
    public DynamicTableRefresh upstreamRead() {
        return upstreamRead;
    }

    /** The number of the list of rows the last refresh left. */
    public long rowsVersion() {
        return rowsVersion;
    }

    /** The session parameters the last refresh ran under. */
    public String session() {
        return session;
    }

    /** Whether the table's rows are mapped to the input rows that answered them. */
    public boolean isMapped() {
        return firstRows != null;
    }

    /** For each input row where the first of the rows it answered stands, then their count; null until mapped. */
    public int[] firstRows() {
        return firstRows;
    }

    /** A hash of each of the table's rows, in their order; null until mapped. */
    public int[] hashes() {
        return hashes;
    }

    /** The identities of each key's input rows, rising; null where the query keeps no key or is not mapped. */
    public Map<Object, long[]> keyRows() {
        return keyRows;
    }
}
