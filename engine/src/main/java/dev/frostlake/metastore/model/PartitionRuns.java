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

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

/**
 * The micro-partition of each row of a dynamic table, in the rows' order, held as runs: rows that came together lie
 * in one partition and mostly stand together, so what is said of a partition is said once for a run of rows and not
 * for each. A list that never changes; two neighbouring runs are of different partitions.
 */
public final class PartitionRuns extends AbstractList<Long> implements RandomAccess {

    private final Long[] partitions;
    /** The position after each run's last row, rising. */
    private final int[] ends;

    PartitionRuns(final Long[] partitions, final int[] ends) {
        this.partitions = partitions;
        this.ends = ends;
    }

    /**
     * The partitions a list holds.
     *
     * @param rows each row's partition
     * @return the same as runs: the list itself where it is runs already
     */
    public static PartitionRuns of(final List<Long> rows) {
        if (rows instanceof PartitionRuns) {
            return (PartitionRuns) rows;
        }
        final PartitionRunsBuilder runs = new PartitionRunsBuilder();
        for (final Long partition : rows) {
            runs.add(partition, 1);
        }
        return runs.build();
    }

    /**
     * The same rows with some partitions given other numbers.
     *
     * @param from the partitions to replace
     * @param to   what each becomes, in step; a null replaces nothing
     * @return the rows' partitions, this list where nothing is replaced
     */
    public PartitionRuns renumbered(final Long[] from, final Long[] to) {
        final PartitionRunsBuilder runs = new PartitionRunsBuilder();
        boolean replaced = false;
        int start = 0;
        for (int run = 0; run < ends.length; run++) {
            Long partition = partitions[run];
            for (int i = 0; i < from.length; i++) {
                if (to[i] != null && partition.equals(from[i])) {
                    partition = to[i];
                    replaced = true;
                    break;
                }
            }
            runs.add(partition, ends[run] - start);
            start = ends[run];
        }
        return replaced ? runs.build() : this;
    }

    /** How many runs there are. */
    public int runs() {
        return ends.length;
    }

    /**
     * A run's partition.
     *
     * @param run the run's number, from 0
     * @return the partition
     */
    public Long partition(final int run) {
        return partitions[run];
    }

    /**
     * Where a run ends.
     *
     * @param run the run's number, from 0
     * @return the position after its last row
     */
    public int end(final int run) {
        return ends[run];
    }

    /**
     * The run a row stands in.
     *
     * @param index the row's position
     * @return the run's number
     */
    public int runAt(final int index) {
        if (index < 0 || index >= size()) {
            throw new IndexOutOfBoundsException("Index " + index + " of a list of " + size());
        }
        final int at = Arrays.binarySearch(ends, index);
        return at >= 0 ? at + 1 : -(at + 1);
    }

    @Override
    public Long get(final int index) {
        return partitions[runAt(index)];
    }

    @Override
    public int size() {
        return ends.length == 0 ? 0 : ends[ends.length - 1];
    }
}
