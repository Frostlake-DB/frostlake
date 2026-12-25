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

package dev.frostlake.executor.operators;

import dev.frostlake.functions.scalar.ArrayFunctionHelper;
import dev.frostlake.storage.Row;
import dev.frostlake.values.VariantOrder;
import dev.frostlake.values.VariantValue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The key of a join whose condition is {@code ARRAY_CONTAINS(value, array)}, alone or with more conjuncts behind it,
 * the value read from one side and the array from the other: the right rows are put together by the value, or by the
 * elements, they hold, for the one statement that joins them, and a left row is paired with those that hold its own.
 *
 * <p>The buckets only propose pairs. Two members the function finds equal always share one, a number falling in the
 * bucket of the double it converts to (see {@link VariantOrder#approximateKey}), and the condition judges every pair
 * proposed. A pair not proposed is one the function answers FALSE for, or NULL where it is the whole condition; the
 * conjuncts behind it are then not evaluated, as they are not when every pair is judged.
 */
public final class ArrayMemberKey {

    private final JoinSideKey value;
    private final JoinSideKey array;
    private final boolean valueOnLeft;
    private final boolean wholeCondition;

    /**
     * @param value          reads the value looked for from a row of its side
     * @param array          reads the array from a row of the other side
     * @param valueOnLeft    whether the value is the left side's
     * @param wholeCondition whether the call is the whole condition: a NULL it answers then keeps no pair, where with a
     *                       conjunct behind it that conjunct is still evaluated
     */
    public ArrayMemberKey(final JoinSideKey value, final JoinSideKey array, final boolean valueOnLeft,
                          final boolean wholeCondition) {
        this.value = value;
        this.array = array;
        this.valueOnLeft = valueOnLeft;
        this.wholeCondition = wholeCondition;
    }

    /** The key as it is shown in a plan. */
    String describe() {
        return value.describe() + " IN " + array.describe();
    }

    /**
     * The right rows each left row may join, as positions in their own order.
     *
     * @param leftRows  the left rows
     * @param rightRows the right rows
     * @return per left row its candidates, or null where a side cannot be read for every row and the condition judges
     *         every pair
     */
    List<List<Integer>> candidates(final List<Row> leftRows, final List<Row> rightRows) {
        final List<Set<String>> rightMembers = membersOf(rightRows, !valueOnLeft);
        final List<Set<String>> leftMembers = rightMembers == null ? null : membersOf(leftRows, valueOnLeft);
        if (leftMembers == null) {
            return null;
        }
        final Map<String, List<Integer>> index = new HashMap<>();
        final List<Integer> judgedAlways = new ArrayList<>();
        final List<Integer> every = new ArrayList<>(rightRows.size());
        for (int r = 0; r < rightMembers.size(); r++) {
            final Integer position = Integer.valueOf(r);
            every.add(position);
            if (rightMembers.get(r) == null) {
                judgedAlways.add(position);
                continue;
            }
            for (final String member : rightMembers.get(r)) {
                List<Integer> bucket = index.get(member);
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    index.put(member, bucket);
                }
                bucket.add(position);
            }
        }
        final List<List<Integer>> candidates = new ArrayList<>(leftRows.size());
        for (final Set<String> members : leftMembers) {
            candidates.add(members == null ? every : gathered(members, index, judgedAlways));
        }
        return candidates;
    }

    /** The positions in the buckets of some members, and those judged always, each once and in order. */
    private static List<Integer> gathered(final Set<String> members, final Map<String, List<Integer>> index,
                                          final List<Integer> judgedAlways) {
        if (members.size() == 1 && judgedAlways.isEmpty()) {
            final List<Integer> bucket = index.get(members.iterator().next());
            return bucket == null ? Collections.<Integer>emptyList() : bucket;
        }
        final BitSet positions = new BitSet();
        for (final Integer position : judgedAlways) {
            positions.set(position.intValue());
        }
        for (final String member : members) {
            final List<Integer> bucket = index.get(member);
            if (bucket != null) {
                for (final Integer position : bucket) {
                    positions.set(position.intValue());
                }
            }
        }
        final List<Integer> gathered = new ArrayList<>();
        for (int at = positions.nextSetBit(0); at >= 0; at = positions.nextSetBit(at + 1)) {
            gathered.add(Integer.valueOf(at));
        }
        return gathered;
    }

    /**
     * The buckets of each row of a side: its value's, or one for each element of its array. A row the call answers
     * NULL for has none where the call is the whole condition, and null, a candidate of every row, elsewhere.
     *
     * @return null where a row's value or array cannot be read
     */
    private List<Set<String>> membersOf(final List<Row> rows, final boolean values) {
        final List<Set<String>> members = new ArrayList<>(rows.size());
        try {
            for (final Row row : rows) {
                final Object read = values ? value.read(row) : array.read(row);
                if (values) {
                    members.add(read == null && !wholeCondition ? null : bucketsOf(read));
                } else if (read == null) {
                    members.add(wholeCondition ? Collections.<String>emptySet() : null);
                } else if (read instanceof VariantValue) {
                    members.add(elementsOf(ArrayFunctionHelper.parseArrayOrSingle(read)));
                } else {
                    return null;
                }
            }
        } catch (final RuntimeException notRead) {
            // The condition raises it for the pair that reaches it, if one does.
            return null;
        }
        return members;
    }

    /**
     * A value's buckets: the member's it is looked for as - a NULL's the array's own missing elements - and, for one
     * read bare rather than as a VARIANT, its text's, which the function finds a string member by as well.
     */
    private static Set<String> bucketsOf(final Object read) {
        final String member =
            VariantOrder.approximateKey(ArrayFunctionHelper.toElementNode(ArrayFunctionHelper.MAPPER, read));
        if (read == null || read instanceof VariantValue || read instanceof String) {
            return Collections.singleton(member);
        }
        final Set<String> buckets = new HashSet<>();
        buckets.add(member);
        buckets.add(VariantOrder.approximateKey(ArrayFunctionHelper.toNode(ArrayFunctionHelper.MAPPER, read.toString())));
        return buckets;
    }

    private static Set<String> elementsOf(final ArrayNode array) {
        final Set<String> members = new HashSet<>();
        if (array != null) {
            for (final JsonNode element : array) {
                members.add(VariantOrder.approximateKey(element));
            }
        }
        return members;
    }
}
