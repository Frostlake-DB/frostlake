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

import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The relations a place inside a subquery reads by name, the nearest select's first: what the statistics may settle
 * there. A name means the relation of the nearest FROM that holds it, so {@code x} inside {@code FROM g x WHERE EXISTS
 * (SELECT 1 FROM h x WHERE x.v > 0)} is H and beside the EXISTS is G; a name the nearest FROM gives to a table
 * function, a pivot or a query hides every relation of the name further out, and only the columns a query passes
 * through from one stored table carry statistics here. A relation an outer join of its FROM extends with NULLs answers one whatever its table
 * holds, but in the ON of that join, which reads the rows before it extends any.
 */
final class EnclosingRelations {

    private final CorrelatedSubqueryRule rule;
    /** The selects around the place, the nearest first. */
    private final List<FrostlakeParser.SelectClauseContext> selects = new ArrayList<>();
    /** Each select's relations by the name its FROM gives them, null for one whose columns carry no statistics. */
    private final List<Map<String, Table>> levels = new ArrayList<>();
    private final Set<Table> extended = Collections.newSetFromMap(new IdentityHashMap<Table, Boolean>());
    /** Whether the place reads the columns of a set operation, which are no relation's. */
    private boolean opaque;
    /** How many selects lie nearer the place than the nearest such set operation, or -1 for none. */
    private int nearerThanSetOperation = -1;
    private CorrelatedFilterFold fold;

    /**
     * @param rule  the rule judging the subquery, which reads its FROM items
     * @param place the expression or the call read
     */
    EnclosingRelations(final CorrelatedSubqueryRule rule, final ParserRuleContext place) {
        this.rule = rule;
        FrostlakeParser.JoinClauseContext joining = null;
        ParseTree below = place;
        // Whether the place stands in a derived table of the FROM reached next, which reads its other items if LATERAL.
        boolean derived = false;
        boolean lateral = false;
        for (ParseTree at = place.getParent(); at != null; below = at, at = at.getParent()) {
            if (at instanceof FrostlakeParser.TableSourceContext) {
                derived |= below == ((FrostlakeParser.TableSourceContext) at).selectStatement();
            } else if (at instanceof FrostlakeParser.TableReferenceContext) {
                lateral |= ((FrostlakeParser.TableReferenceContext) at).LATERAL() != null;
            } else if (at instanceof FrostlakeParser.JoinClauseContext) {
                final FrostlakeParser.JoinClauseContext join = (FrostlakeParser.JoinClauseContext) at;
                if (below == join.booleanExpr()) {
                    joining = join;
                } else {
                    lateral |= join.LATERAL() != null;
                }
            } else if (at instanceof FrostlakeParser.SelectClauseContext) {
                if (!derived || lateral) {
                    addSelect((FrostlakeParser.SelectClauseContext) at, joining);
                }
                joining = null;
                derived = false;
                lateral = false;
            } else if (at instanceof FrostlakeParser.SelectStatementContext
                    && !(below instanceof FrostlakeParser.SelectOperandContext)
                    && !(below instanceof FrostlakeParser.WithClauseContext)) {
                // An ORDER BY or a LIMIT reads the select it stands after.
                final FrostlakeParser.SelectClauseContext ordered =
                    CorrelatedSubqueryRule.mainClause((FrostlakeParser.SelectStatementContext) at);
                if (ordered == null) {
                    nearerThanSetOperation = nearerThanSetOperation < 0 ? selects.size() : nearerThanSetOperation;
                } else {
                    addSelect(ordered, null);
                }
            }
        }
        int own = selects.size();
        while (own > 0 && !rule.isOwn(selects.get(own - 1))) {
            own--;
        }
        // The selects past the subquery's own are the outer query's, whose relations are handed to the rule by name.
        selects.subList(own, selects.size()).clear();
        levels.subList(own, levels.size()).clear();
        opaque = nearerThanSetOperation == 0 || nearerThanSetOperation > 0 && nearerThanSetOperation < own;
    }

    private void addSelect(final FrostlakeParser.SelectClauseContext select,
                           final FrostlakeParser.JoinClauseContext joining) {
        final Map<String, Table> named = new LinkedHashMap<>();
        if (select.tableExpression() != null) {
            addFrom(select.tableExpression(), named, joining);
            if (select.whereClause() != null && holdsOuterMarker(select.whereClause())) {
                // A (+) makes the comma join an outer one: which relation it extends is not told apart here.
                for (final Table relation : named.values()) {
                    if (relation != null) {
                        extended.add(relation);
                    }
                }
            }
        }
        selects.add(select);
        levels.add(named);
    }

    /** Whether a condition marks a column with (+), outside any query nested in it. */
    private static boolean holdsOuterMarker(final ParseTree node) {
        if (node instanceof FrostlakeParser.OuterJoinColumnExprContext) {
            return true;
        }
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return false;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (holdsOuterMarker(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Adds a FROM's relations, through parenthesised joins, noting those its outer joins extend.
     *
     * @param joining the join whose ON the place stands in, or null: it and the joins after it extend no row there
     */
    private void addFrom(final ParseTree from, final Map<String, Table> named,
                         final FrostlakeParser.JoinClauseContext joining) {
        final List<Table> before = new ArrayList<>();
        boolean extending = true;
        for (int i = 0; i < from.getChildCount(); i++) {
            final ParseTree child = from.getChild(i);
            final FrostlakeParser.JoinClauseContext join = child instanceof FrostlakeParser.JoinClauseContext
                ? (FrostlakeParser.JoinClauseContext) child : null;
            final FrostlakeParser.TableReferenceContext reference = join != null ? join.tableReference()
                : child instanceof FrostlakeParser.TableReferenceContext
                    ? (FrostlakeParser.TableReferenceContext) child : null;
            if (reference == null) {
                continue;
            }
            final List<Table> added = new ArrayList<>();
            addRelation(reference, named, added, joining);
            extending &= join == null || join != joining;
            if (join != null && extending) {
                final FrostlakeParser.JoinTypeContext type = join.joinType();
                if (join.ASOF() != null || type != null && (type.LEFT() != null || type.FULL() != null)) {
                    extended.addAll(added);
                }
                if (type != null && (type.RIGHT() != null || type.FULL() != null)) {
                    extended.addAll(before);
                }
            }
            before.addAll(added);
        }
    }

    private void addRelation(final FrostlakeParser.TableReferenceContext reference, final Map<String, Table> named,
                             final List<Table> added, final FrostlakeParser.JoinClauseContext joining) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        final String alias = rule.aliasOf(reference);
        if (source != null && source.tableReference() != null) {
            // The relations of a parenthesised join answer to their own names.
            final Map<String, Table> inner = new LinkedHashMap<>();
            addFrom(source, inner, joining);
            for (final Map.Entry<String, Table> relation : inner.entrySet()) {
                named.putIfAbsent(relation.getKey(), relation.getValue());
                if (relation.getValue() != null) {
                    added.add(relation.getValue());
                }
            }
            return;
        }
        final boolean plain = source != null && reference.identifierList() == null && reference.pivotClause() == null
            && reference.unpivotClause() == null && reference.matchRecognizeClause() == null;
        final Table stored = plain && source.tableQualifiedName() != null ? rule.storedTable(source) : null;
        final Table table = stored != null || !plain ? stored : rule.passedThroughRelation(reference);
        final String name = alias != null ? alias : source != null && source.tableQualifiedName() != null
            ? CorrelatedSubqueryRule.lastNamePart(source.tableQualifiedName()) : null;
        if (table != null) {
            added.add(table);
        }
        // An unnamed relation is kept too: a bare name may read it.
        final String key = name != null ? name : "\u0000" + named.size();
        if (!named.containsKey(key)) {
            named.put(key, table);
        }
    }

    /**
     * The stored relations of the selects around the place by name, the nearest select's first and each name its
     * nearest select's.
     *
     * @return the relations
     */
    Map<String, Table> stored() {
        final Map<String, Table> relations = new LinkedHashMap<>();
        for (final Map<String, Table> level : levels) {
            for (final Map.Entry<String, Table> relation : level.entrySet()) {
                if (relation.getValue() != null && !hides(level, relation.getKey())) {
                    relations.put(relation.getKey(), relation.getValue());
                }
            }
        }
        return relations;
    }

    /** Whether a select nearer the place than {@code level} gives a name to a relation of its own. */
    private boolean hides(final Map<String, Table> level, final String name) {
        for (final Map<String, Table> nearer : levels) {
            if (nearer == level) {
                return false;
            }
            if (nearer.containsKey(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * What the statistics of the relations around the place settle, the outer query's own beyond them.
     *
     * @param executor the executor
     * @param outer    the outer query's relations by name
     * @return the fold
     */
    CorrelatedFilterFold fold(final QueryExecutor executor, final Map<String, Table> outer) {
        if (fold == null) {
            final Map<String, Table> relations = stored();
            for (final Map.Entry<String, Table> relation : outer.entrySet()) {
                if (!hides(null, relation.getKey())) {
                    relations.put(relation.getKey(), relation.getValue());
                }
            }
            if (outer instanceof ScopeRelations) {
                extended.addAll(((ScopeRelations) outer).nullExtended());
            }
            fold = new CorrelatedFilterFold(executor, relations, extended);
        }
        return fold;
    }

    /**
     * Whether every column an expression names outside its own queries reads a stored relation or the outer row, so
     * that the statistics may speak of it: a column of a derived table does not, though a relation further out carries
     * one of its name.
     *
     * @param expression the expression
     * @return whether the statistics may be asked of it
     */
    boolean readsStoredColumns(final ParseTree expression) {
        if (expression instanceof FrostlakeParser.SelectStatementContext) {
            return true;
        }
        if (expression instanceof FrostlakeParser.QualifiedNameExprContext) {
            final List<String> parts =
                CorrelatedSubqueryRule.partsOf(((FrostlakeParser.QualifiedNameExprContext) expression).qualifiedName());
            return !opaque && level(parts.size() == 1 ? null : parts.get(parts.size() - 2),
                parts.get(parts.size() - 1)) != UNKNOWN;
        }
        for (int i = 0; i < expression.getChildCount(); i++) {
            if (!readsStoredColumns(expression.getChild(i))) {
                return false;
            }
        }
        return true;
    }

    private static final int OUTER = -1;
    private static final int UNKNOWN = -2;

    /** The select around the place a name reads, by its number, {@link #OUTER} for none or {@link #UNKNOWN}. */
    private int level(final String qualifier, final String column) {
        for (int i = 0; i < levels.size(); i++) {
            if (qualifier != null) {
                if (levels.get(i).containsKey(qualifier)) {
                    return levels.get(i).get(qualifier) == null ? UNKNOWN : i;
                }
                continue;
            }
            if (carrying(i, column) != null) {
                return i;
            }
            if (rule.namesIn(selects.get(i)).resolvesBare(column)) {
                return UNKNOWN;
            }
        }
        return OUTER;
    }

    /** The one stored relation of a select carrying a column, or null where none or two do. */
    private Table carrying(final int select, final String column) {
        Table owner = null;
        for (final Table relation : levels.get(select).values()) {
            if (relation != null && relation != owner && relation.hasColumn(column)) {
                if (owner != null) {
                    return null;
                }
                owner = relation;
            }
        }
        return owner;
    }

    /**
     * The stored relation of a select around the place a column is read from.
     *
     * @param qualifier the column's qualifier, or null for a bare name
     * @param column    the column
     * @return the relation, or null for the outer row's column and one that carries no statistics
     */
    Table owner(final String qualifier, final String column) {
        final int select = opaque ? UNKNOWN : level(qualifier, column);
        return select < 0 ? null : qualifier == null ? carrying(select, column) : levels.get(select).get(qualifier);
    }

    /**
     * Whether a name reads the outer row, past every select around the place.
     *
     * @param qualifier the column's qualifier, or null for a bare name
     * @param column    the column
     * @return whether it does
     */
    boolean readsOuter(final String qualifier, final String column) {
        return !opaque && level(qualifier, column) == OUTER;
    }

    /**
     * Whether an outer join may answer NULL for a relation's columns at the place.
     *
     * @param relation the relation
     * @return whether it is extended
     */
    boolean isExtended(final Table relation) {
        return extended.contains(relation);
    }
}
