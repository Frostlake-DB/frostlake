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

import java.util.Arrays;

/** Lays out the micro-partitions of a dynamic table's rows run by run (see {@link PartitionRuns}). */
public final class PartitionRunsBuilder {

    private Long[] partitions = new Long[16];
    private int[] ends = new int[16];
    private int runs;
    private int size;

    /**
     * Adds rows of one partition after those added.
     *
     * @param partition the partition
     * @param rows      how many rows; none adds nothing
     */
    public void add(final Long partition, final int rows) {
        if (rows <= 0) {
            return;
        }
        size += rows;
        if (runs > 0 && (partitions[runs - 1] == partition || partitions[runs - 1].equals(partition))) {
            ends[runs - 1] = size;
            return;
        }
        if (runs == ends.length) {
            partitions = Arrays.copyOf(partitions, runs * 2);
            ends = Arrays.copyOf(ends, runs * 2);
        }
        partitions[runs] = partition;
        ends[runs++] = size;
    }

    /** The rows added. */
    public PartitionRuns build() {
        return new PartitionRuns(Arrays.copyOf(partitions, runs), Arrays.copyOf(ends, runs));
    }
}
