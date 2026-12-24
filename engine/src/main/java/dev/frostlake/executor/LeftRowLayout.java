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

import dev.frostlake.executor.expressions.OuterNameBindings;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.storage.Row;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Where the names of a lateral item's left row are read from: every name the relations to the left answer to and
 * the place in the combined row its value stands at, worked out once for the rows of one width. The names depend
 * on the relations alone; only the values are a row's own, so binding a row is one write for each name.
 *
 * <p>The names are those {@code QueryExecutor.lateralContextOf} documents, bound in the order and under the
 * rules it gives: each column bare, under its relation's name and under every FROM key that names the relation;
 * first upper-cased, where a name several columns fold to reads the first of them whose value is not NULL, then
 * in its exact spelling, where the last column so spelled is the one read. The columns that carry a collation are
 * recorded under their exact names.
 */
final class LeftRowLayout {

    // The layouts this thread has worked out so far (see laidOut).
    private static final ThreadLocal<long[]> LAID_OUT = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    private final int width;
    /** The names in the order a row first binds them. */
    private final String[] names;
    /** The place each name reads; for a name of {@link #folded} the first of its places. */
    private final int[] places;
    /** For a name several columns fold to and none spells: every place, in the columns' order; null otherwise. */
    private final int[][] folded;
    private final Map<String, TableColumn> collated;
    private final int capacity;

    private LeftRowLayout(final int width, final Map<String, List<Integer>> bound,
                          final Map<String, TableColumn> collated) {
        this.width = width;
        this.names = new String[bound.size()];
        this.places = new int[bound.size()];
        this.folded = new int[bound.size()][];
        int at = 0;
        for (final Map.Entry<String, List<Integer>> name : bound.entrySet()) {
            names[at] = name.getKey();
            final List<Integer> read = name.getValue();
            places[at] = read.get(0).intValue();
            if (read.size() > 1) {
                folded[at] = new int[read.size()];
                for (int i = 0; i < read.size(); i++) {
                    folded[at][i] = read.get(i).intValue();
                }
            }
            at++;
        }
        this.collated = collated;
        // The table a map grown one name at a time ends with, so the names stand in it as they always have.
        int grown = 16;
        while (bound.size() > grown * 3 / 4) {
            grown *= 2;
        }
        this.capacity = grown;
    }

    /**
     * The layout of the rows of one width.
     *
     * @param scope       the relations to the left, by the names the query gives them
     * @param scopeTables the relations to the left, in combined-row order
     * @param width       the number of values a row holds
     * @return the layout
     */
    static LeftRowLayout of(final Map<String, Table> scope, final List<Table> scopeTables, final int width) {
        LAID_OUT.get()[0]++;
        final Map<String, List<Integer>> bound = new LinkedHashMap<>();
        final Map<String, TableColumn> collated = new HashMap<>();
        for (int pass = 0; pass < 2; pass++) {
            int offset = 0;
            for (final Table t : scopeTables) {
                for (int i = 0; i < t.columnCount() && offset + i < width; i++) {
                    final TableColumn column = t.columnsView().get(i);
                    final String colName = column.getName();
                    final Integer place = Integer.valueOf(offset + i);
                    bind(bound, colName, place, pass);
                    bind(bound, t.getName() + "." + colName, place, pass);
                    noteCollation(collated, colName, column, pass);
                    noteCollation(collated, t.getName() + "." + colName, column, pass);
                    for (final Map.Entry<String, Table> entry : scope.entrySet()) {
                        if (entry.getValue() == t) {
                            bind(bound, entry.getKey() + "." + colName, place, pass);
                            noteCollation(collated, entry.getKey() + "." + colName, column, pass);
                        }
                    }
                }
                offset += t.columnCount();
            }
        }
        return new LeftRowLayout(width, bound, collated);
    }

    /** One binding: first under the upper-cased name, beside any column that folds to it; then under the exact one. */
    private static void bind(final Map<String, List<Integer>> bound, final String name, final Integer place,
                             final int pass) {
        if (pass == 0) {
            final String upper = name.toUpperCase(Locale.ROOT);
            List<Integer> places = bound.get(upper);
            if (places == null) {
                places = new ArrayList<>();
                bound.put(upper, places);
            }
            places.add(place);
        } else {
            final List<Integer> exact = new ArrayList<>();
            exact.add(place);
            bound.put(name, exact);
        }
    }

    private static void noteCollation(final Map<String, TableColumn> collated, final String name,
                                      final TableColumn column, final int pass) {
        if (pass == 0) {
            return;
        }
        if (column.getCollation() != null) {
            collated.put(name, column);
        } else {
            collated.remove(name);
        }
    }

    /** @return every name a row binds, in the order it binds them */
    String[] names() {
        return names;
    }

    /**
     * Whether a row binds a name.
     *
     * @param name the name, spelled as it is bound
     * @return whether it is one of {@link #names}
     */
    boolean holds(final String name) {
        for (final String bound : names) {
            if (bound.equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the layout is that of a row.
     *
     * @param leftRow the row
     * @return whether the row has the width the layout was worked out for
     */
    boolean fits(final Row leftRow) {
        return leftRow.getValues().size() == width;
    }

    /**
     * The names of one row.
     *
     * @param leftRow a row of the layout's width
     * @param spare   the names this layout bound for an earlier row, to hold this row's values in their place, when
     *                nothing was added to them since and nothing reads them any more; or null
     * @return the row's values by every name the relations to the left answer to
     */
    LeftRowNames bind(final Row leftRow, final LeftRowNames spare) {
        final LeftRowNames bound = spare != null ? spare : new LeftRowNames(capacity);
        final List<Object> values = leftRow.getValues();
        for (int i = 0; i < names.length; i++) {
            Object value = values.get(places[i]);
            if (value == null && folded[i] != null) {
                for (int k = 1; k < folded[i].length && value == null; k++) {
                    value = values.get(folded[i][k]);
                }
            }
            bound.put(names[i], value);
        }
        if (spare == null) {
            // Names bound before hold the record already: the columns are the same for every row.
            OuterNameBindings.recordCollations(bound, collated, null);
        }
        return bound;
    }

    /**
     * How many layouts this thread has worked out so far. A lateral item works one out for the rows to its left,
     * however many they are; the difference between two readings is the number worked out between them.
     *
     * @return the count
     */
    static long laidOut() {
        return LAID_OUT.get()[0];
    }
}
