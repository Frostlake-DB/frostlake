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

package dev.frostlake.executor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The numbers ROW_NUMBER gives the rows of one input, worked out over places rather than row by row: the rows are
 * dealt to their partitions in one pass, each partition's places are put in order, and a row's number is its place
 * among them. Rows that tie keep the order they came in, and a row object the input holds twice is numbered twice.
 */
final class RowNumbers {

    /** How many rows were numbered in one pass so far: an engine's tests read it. */
    private static final AtomicLong ROWS_NUMBERED = new AtomicLong();

    /** Each row's partition, partitions counted in the order their first rows came. */
    private final int[] partitionOf;
    private final Map<List<Object>, Integer> partitions = new HashMap<>();

    /**
     * Starts with no row dealt.
     *
     * @param rows how many rows the input holds
     */
    RowNumbers(final int rows) {
        this.partitionOf = new int[rows];
    }

    /**
     * Deals a row to its partition.
     *
     * @param place the row's place in the input
     * @param key   what its PARTITION BY keys read, compared value by value
     */
    void deal(final int place, final List<Object> key) {
        final Integer next = Integer.valueOf(partitions.size());
        final Integer known = partitions.putIfAbsent(key, next);
        partitionOf[place] = known == null ? next.intValue() : known.intValue();
    }

    /**
     * The rows' places, partition after partition, each partition's in the order its rows came.
     *
     * @param starts receives where each partition starts, and behind the last one the count of rows
     * @return the places
     */
    int[] placesByPartition(final int[] starts) {
        for (final int partition : partitionOf) {
            starts[partition + 1]++;
        }
        for (int i = 1; i < starts.length; i++) {
            starts[i] += starts[i - 1];
        }
        final int[] filled = Arrays.copyOf(starts, starts.length);
        final int[] places = new int[partitionOf.length];
        for (int place = 0; place < partitionOf.length; place++) {
            places[filled[partitionOf[place]]++] = place;
        }
        return places;
    }

    /** How many rows were numbered in one pass since the engine started, whichever query asked. */
    static long rowsNumbered() {
        return ROWS_NUMBERED.get();
    }

    /** Counts the input's rows as numbered. */
    void numbered() {
        ROWS_NUMBERED.addAndGet(partitionOf.length);
    }

    /** How many partitions the rows dealt so far make. */
    int partitionCount() {
        return partitions.size();
    }

    /**
     * Puts one partition's places in the order of the window's ORDER BY.
     *
     * @param places     the places, ordered in place between the two bounds
     * @param from       where the partition starts
     * @param to         where it ends, not included
     * @param keys       each of its rows' ORDER BY keys, by its place counted from the partition's start
     * @param ascending  each key's direction
     * @param nullsFirst where each key puts NULL, or null where it does not say
     */
    static void order(final int[] places, final int from, final int to, final Object[][] keys,
                      final boolean[] ascending, final Boolean[] nullsFirst) {
        final List<Integer> order = new ArrayList<>(to - from);
        for (int i = 0; i < to - from; i++) {
            order.add(Integer.valueOf(i));
        }
        Collections.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(final Integer one, final Integer other) {
                final Object[] left = keys[one.intValue()];
                final Object[] right = keys[other.intValue()];
                for (int i = 0; i < ascending.length; i++) {
                    final int compared =
                        ValueComparisons.compareOrderKey(left[i], right[i], ascending[i], nullsFirst[i]);
                    if (compared != 0) {
                        return compared;
                    }
                }
                return 0;
            }
        });
        final int[] came = Arrays.copyOfRange(places, from, to);
        for (int i = 0; i < came.length; i++) {
            places[from + i] = came[order.get(i).intValue()];
        }
    }
}
