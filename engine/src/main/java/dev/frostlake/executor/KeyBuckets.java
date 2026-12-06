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

import dev.frostlake.executor.operators.JoinOperator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The rows of one side of a DML join - an UPDATE's or a DELETE's sources, a MERGE's source or target - bucketed by
 * the columns a condition's equalities key them by, so a row of the other side is judged only against the rows of
 * its bucket rather than against every row. A bucket holds its rows in their order, so the first of them that the
 * condition joins is the first of all of them it joins. The buckets are a candidate filter only: values the
 * condition finds equal always share a bucket (see {@link JoinOperator#bucketValue}), and every candidate is still
 * judged by the whole condition.
 */
final class KeyBuckets {

    private final Map<List<Object>, List<Integer>> buckets;
    private final int size;

    private KeyBuckets(final Map<List<Object>, List<Integer>> buckets, final int size) {
        this.buckets = buckets;
        this.size = size;
    }

    /**
     * Buckets rows by their key columns.
     *
     * @param rows    each row's values
     * @param columns the key columns
     * @return the buckets, or null when a key cell holds a deferred fault, which only the condition may raise
     */
    static KeyBuckets of(final List<List<Object>> rows, final int[] columns) {
        final Map<List<Object>, List<Integer>> buckets = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            final List<Object> key = keyOf(rows.get(i), columns);
            if (key == null) {
                return null;
            }
            List<Integer> bucket = buckets.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>(1);
                buckets.put(key, bucket);
            }
            bucket.add(Integer.valueOf(i));
        }
        return new KeyBuckets(buckets, rows.size());
    }

    /**
     * The positions of the bucketed rows a row of the other side may join, in their order.
     *
     * @param values  the other side's row
     * @param columns its key columns, position by position with the bucketed side's
     * @return the positions; every position when the row's key holds a deferred fault
     */
    List<Integer> candidates(final List<Object> values, final int[] columns) {
        final List<Object> key = keyOf(values, columns);
        if (key == null) {
            final List<Integer> every = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                every.add(Integer.valueOf(i));
            }
            return every;
        }
        final List<Integer> bucket = buckets.get(key);
        return bucket != null ? bucket : Collections.<Integer>emptyList();
    }

    /**
     * The rows of a list at the positions {@link #candidates} answers.
     *
     * @param rows    the bucketed rows
     * @param values  the other side's row
     * @param columns its key columns
     * @param <T>     what a row is
     * @return the rows, in their order
     */
    <T> List<T> select(final List<T> rows, final List<Object> values, final int[] columns) {
        final List<Integer> at = candidates(values, columns);
        final List<T> selected = new ArrayList<>(at.size());
        for (final Integer position : at) {
            selected.add(rows.get(position.intValue()));
        }
        return selected;
    }

    /** A row's key, or null when one of its key cells holds a deferred fault. */
    private static List<Object> keyOf(final List<Object> values, final int[] columns) {
        final List<Object> key = new ArrayList<>(columns.length);
        for (final int column : columns) {
            final Object value = column < values.size() ? values.get(column) : null;
            if (value instanceof DeferredFault) {
                return null;
            }
            key.add(JoinOperator.bucketValue(value));
        }
        return key;
    }
}
