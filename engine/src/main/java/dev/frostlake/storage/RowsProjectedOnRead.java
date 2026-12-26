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

import java.util.ArrayList;
import java.util.List;

/**
 * What a projection of columns alone answers over a scan's rows - a view's body that selects a table's columns,
 * renames some and leaves some out: row for row the scan's, each projected when it is first read, and knowing of each
 * column the statistics the scan knows of the column it is. A filter over the view on a column that is a clustering
 * key of the table skips the chunks a filter over the table skips, and their rows are not projected.
 */
public final class RowsProjectedOnRead extends RowsMadeOnRead {

    /** In place of a source column, for a column that answers NULL in every row. */
    public static final int NONE = -1;

    // The rows this thread's reads have projected so far (see rowsProjected).
    private static final ThreadLocal<long[]> ROWS_PROJECTED = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    private final List<Row> scanned;
    private final ChunkDescribed scan;
    private final int[] sources;

    private RowsProjectedOnRead(final List<Row> scanned, final int[] sources) {
        super(scanned.size());
        this.scanned = scanned;
        this.scan = (ChunkDescribed) scanned;
        this.sources = sources.clone();
    }

    /**
     * @param scanned the scan's rows, a list that knows its chunks and that nothing changes any more
     * @param sources for each column answered, the position of the column of the scan it is, or {@link #NONE}
     * @return the rows projected
     */
    public static RowsProjectedOnRead of(final List<Row> scanned, final int[] sources) {
        return new RowsProjectedOnRead(scanned, sources);
    }

    /**
     * How many rows the reads run by this thread have projected out of such lists so far.
     *
     * @return the count
     */
    public static long rowsProjected() {
        return ROWS_PROJECTED.get()[0];
    }

    @Override
    Row made(final int index) {
        ROWS_PROJECTED.get()[0]++;
        final Row row = scanned.get(index);
        final List<Object> values = new ArrayList<Object>(sources.length);
        for (final int source : sources) {
            values.add(source == NONE ? null : row.getValue(source));
        }
        return Row.of(values);
    }

    /** Whether a position answered is a column of the scan. */
    private boolean isColumn(final int column) {
        return column >= 0 && column < sources.length && sources[column] != NONE;
    }

    @Override
    public boolean describes(final int column) {
        return isUnchanged() && isColumn(column) && scan.describes(sources[column]);
    }

    @Override
    public ChunkBounds bounds(final int chunk, final int column) {
        return describes(column) ? scan.bounds(chunk, sources[column]) : null;
    }

    @Override
    public List<Object> keptBounds(final int column) {
        return isUnchanged() && isColumn(column) ? scan.keptBounds(sources[column]) : null;
    }

    @Override
    public void keepBounds(final int column, final List<Object> leastAndGreatest) {
        if (isUnchanged() && isColumn(column)) {
            scan.keepBounds(sources[column], leastAndGreatest);
        }
    }
}
