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

import dev.frostlake.executor.expressions.ColumnReferenceCollectWalk;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The names a VALUES clause in a FROM item can resolve outside itself: the columns of the relations written before
 * it in the same FROM clause, and the names of the query a subquery holding it is compiled within. A VALUES item is
 * a constant, so an item that reads such a name resolves it and is then refused as no constant:
 * {@code FROM fy, (VALUES (1), (fy.id))} is {@code Invalid expression [FY.ID] in VALUES clause}, while a name found
 * nowhere is still {@code invalid identifier}, and is reported first: in
 * {@code FROM fy, LATERAL (SELECT * FROM VALUES (fy.id), (zz))} it is {@code invalid identifier 'ZZ'}. A LATERAL
 * VALUES clause is refused the same way, {@code FROM fy, LATERAL (VALUES (fy.id))}, and a name a subquery holding the
 * clause reads from the query around it is echoed as a correlation, {@code CORRELATION(FY.ID)}.
 */
final class ValuesOuterNames {

    private static final ThreadLocal<Set<String>> LEFT_NAMES = new ThreadLocal<Set<String>>();

    private ValuesOuterNames() {
    }

    /**
     * Offers the columns of the relations written before a FROM item to a VALUES clause planned as that item.
     *
     * @param relations the relations before the item, by the names they answer to; null offers none
     * @return the names offered before, to put back with {@link #end}
     */
    static Set<String> begin(final Map<String, Table> relations) {
        final Set<String> previous = LEFT_NAMES.get();
        if (relations == null) {
            LEFT_NAMES.remove();
            return previous;
        }
        LEFT_NAMES.set(namesOf(relations));
        return previous;
    }

    /**
     * The qualified columns of relations.
     *
     * @param relations the relations, by the names they answer to
     * @return each column with its relation's name
     */
    static Set<String> namesOf(final Map<String, Table> relations) {
        final Set<String> names = new HashSet<>();
        for (final Map.Entry<String, Table> relation : relations.entrySet()) {
            if (relation.getKey() == null || relation.getValue() == null) {
                continue;
            }
            for (final TableColumn column : relation.getValue().getColumns()) {
                names.add(relation.getKey() + "." + column.getName());
            }
        }
        return names;
    }

    /**
     * Whether an item names a column found in none of the relations before the clause, nor in the query around it.
     *
     * @param item      the item, parsed, or null
     * @param leftNames the columns of the relations before the clause
     * @return whether such a name is read
     */
    static boolean readsUnknown(final Expression item, final Set<String> leftNames) {
        final Map<String, Object> enclosing = SubqueryCompilation.outerNames();
        for (final ColumnReferenceExpression reference : referencesOf(item)) {
            final String key = keyOf(reference);
            if (key == null || !inLeft(reference, key, leftNames)
                    && (enclosing == null || !enclosing.containsKey(key))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Puts back the names {@link #begin} displaced.
     *
     * @param previous the names offered before
     */
    static void end(final Set<String> previous) {
        if (previous == null) {
            LEFT_NAMES.remove();
        } else {
            LEFT_NAMES.set(previous);
        }
    }

    /**
     * The names offered to the VALUES clause being planned, taken so that no clause nested in its items sees them.
     *
     * @return the names, or null when none are offered
     */
    static Set<String> take() {
        final Set<String> names = LEFT_NAMES.get();
        LEFT_NAMES.remove();
        return names;
    }

    /**
     * Whether an item names only columns found outside the clause.
     *
     * @param item      the item, parsed, or null
     * @param leftNames the columns of the relations before the clause, or null
     * @param lateral   the names of the row a LATERAL clause is read for, or null
     * @return whether every name the item reads is such a column, and it reads one
     */
    static boolean readsOnlyOuter(final Expression item, final Set<String> leftNames,
                                  final Map<String, Object> lateral) {
        final List<ColumnReferenceExpression> references = referencesOf(item);
        if (references.isEmpty()) {
            return false;
        }
        final Map<String, Object> enclosing = SubqueryCompilation.outerNames();
        for (final ColumnReferenceExpression reference : references) {
            final String key = keyOf(reference);
            if (key == null || !(inLeft(reference, key, leftNames) || lateral != null && lateral.containsKey(key)
                    || enclosing != null && enclosing.containsKey(key))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether an item that names only columns outside the clause reads one through the query a subquery holding the
     * clause is compiled in, rather than from a relation before it: such a name is a correlation, echoed
     * {@code CORRELATION(FY.ID)}.
     *
     * @param item      the item, parsed
     * @param leftNames the columns of the relations before the clause, or null
     * @param lateral   the names of the row a LATERAL clause is read for, or null
     * @return whether the item reads a correlation
     */
    static boolean readsCorrelation(final Expression item, final Set<String> leftNames,
                                    final Map<String, Object> lateral) {
        for (final ColumnReferenceExpression reference : referencesOf(item)) {
            final String key = keyOf(reference);
            if (key != null && !inLeft(reference, key, leftNames) && (lateral == null || !lateral.containsKey(key))) {
                return true;
            }
        }
        return false;
    }

    private static List<ColumnReferenceExpression> referencesOf(final Expression item) {
        if (item == null) {
            return new ArrayList<>();
        }
        final ColumnReferenceCollectWalk walk = new ColumnReferenceCollectWalk();
        item.accept(walk);
        return walk.references();
    }

    /** A name as the scopes record it, or null for a positional or nameless reference. */
    private static String keyOf(final ColumnReferenceExpression reference) {
        if (reference.getPositionalOrdinal() > 0 || reference.getColumnName() == null) {
            return null;
        }
        return (reference.isQualified() ? reference.getTableName() + "." : "") + reference.getColumnName();
    }

    private static boolean inLeft(final ColumnReferenceExpression reference, final String key,
                                  final Set<String> leftNames) {
        return leftNames != null && reference.isQualified() && containsIgnoringCase(leftNames, key);
    }

    private static boolean containsIgnoringCase(final Set<String> names, final String key) {
        if (names.contains(key)) {
            return true;
        }
        final String upper = key.toUpperCase(Locale.ROOT);
        for (final String name : names) {
            if (name.toUpperCase(Locale.ROOT).equals(upper)) {
                return true;
            }
        }
        return false;
    }
}
