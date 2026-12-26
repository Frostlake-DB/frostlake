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

import java.util.List;

/**
 * The rows a scan read from rows that are kept as lists of values and never change - a dynamic table's, as a
 * refresh left them - each handed out as the reader's own copy, made when the row is first read. A filter that
 * skips chunks of the scan by their statistics (see {@link ChunkDescribed}) reads the rows of the chunks it does
 * not skip, and the rows of the others are never copied.
 */
public final class RowsCopiedOnRead extends RowsMadeOnRead {

    // The rows this thread's reads have copied so far (see rowsCopied).
    private static final ThreadLocal<long[]> ROWS_COPIED = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    private final List<List<Object>> stored;
    private final ChunkBoundsSource source;
    private final int[] columns;

    /**
     * @param stored  the rows as they are kept, each as its values; nothing changes them
     * @param source  what knows the statistics of the chunks those rows lie in, position by position
     * @param columns the positions of the columns statistics are kept of
     */
    public RowsCopiedOnRead(final List<List<Object>> stored, final ChunkBoundsSource source, final int[] columns) {
        super(stored.size());
        this.stored = stored;
        this.source = source;
        this.columns = columns.clone();
    }

    @Override
    Row made(final int index) {
        // The row's own array of the stored values: the stored list is read, never kept.
        ROWS_COPIED.get()[0]++;
        return Row.of(stored.get(index));
    }

    /**
     * How many rows the reads run by this thread have copied out of such lists so far: the rows a filter read of
     * the chunks it did not skip, and every row of a list something else read whole.
     *
     * @return the count
     */
    public static long rowsCopied() {
        return ROWS_COPIED.get()[0];
    }

    @Override
    public List<Object> keptBounds(final int column) {
        return !isUnchanged() ? null : source.columnBounds(column);
    }

    @Override
    public void keepBounds(final int column, final List<Object> leastAndGreatest) {
        if (isUnchanged()) {
            source.keepColumnBounds(column, leastAndGreatest);
        }
    }

    @Override
    public boolean describes(final int column) {
        if (!isUnchanged()) {
            return false;
        }
        for (final int known : columns) {
            if (known == column) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ChunkBounds bounds(final int chunk, final int column) {
        if (chunk < 0 || chunk >= chunks() || !describes(column)) {
            return null;
        }
        return source.boundsOf(chunk, column);
    }
}
