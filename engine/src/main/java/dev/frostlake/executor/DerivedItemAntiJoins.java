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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The anti-joins (see {@link NullableAntiJoins}) that stand as select items of the derived tables a query reads. The
 * account merges such a table into the query reading it, so {@code SELECT * FROM (SELECT id, k NOT IN (SELECT k FROM
 * wn) AS x FROM o)} over a {@code wn.k} holding a NULL is refused as the select standing alone is, placed at the
 * item's query (live-verified). An item nobody reads is never computed and is not judged, nor is any item of a table
 * whose reader keeps no row.
 */
final class DerivedItemAntiJoins {

    private final QueryExecutor executor;

    private DerivedItemAntiJoins(final QueryExecutor executor) {
        this.executor = executor;
    }

    /**
     * The refusal of the first derived table's select item that the account cannot evaluate, or null.
     *
     * @param executor       the executor
     * @param clause         the select reading the derived tables
     * @param lateralContext the outer row of a query run for one, or null
     * @return the refusal, placed, or null
     */
    static RuntimeException refusal(final QueryExecutor executor, final FrostlakeParser.SelectClauseContext clause,
                                    final Map<String, Object> lateralContext) {
        if (lateralContext != null || RelationBody.isActive() || RelationShapeOnly.isActive()
                || SubqueryCompilation.outerNames() != null) {
            return null;
        }
        return new DerivedItemAntiJoins(executor).ofReader(clause);
    }

    private RuntimeException ofReader(final FrostlakeParser.SelectClauseContext reader) {
        final FrostlakeParser.TableExpressionContext from = reader.tableExpression();
        if (from == null) {
            return null;
        }
        for (final FrostlakeParser.TableReferenceContext reference : references(from)) {
            if (reference.LATERAL() != null || reference.tableSource() == null
                    || reference.tableSource().selectStatement() == null || executor.keepsNoRow(reference)) {
                continue;
            }
            final RuntimeException refused = ofBody(reference, reference.tableSource().selectStatement());
            if (refused != null) {
                return refused;
            }
        }
        return null;
    }

    private static List<FrostlakeParser.TableReferenceContext> references(
            final FrostlakeParser.TableExpressionContext from) {
        final List<FrostlakeParser.TableReferenceContext> references = new ArrayList<>(from.tableReference());
        for (final FrostlakeParser.JoinClauseContext join : from.joinClause()) {
            references.add(join.tableReference());
        }
        return references;
    }

    private RuntimeException ofBody(final FrostlakeParser.TableReferenceContext reference,
                                    final FrostlakeParser.SelectStatementContext body) {
        for (final FrostlakeParser.SelectOperandContext arm : body.selectOperand()) {
            final FrostlakeParser.SelectClauseContext clause = arm.selectClause();
            if (clause == null) {
                continue;
            }
            final RuntimeException nested = ofReader(clause);
            if (nested != null) {
                return nested;
            }
            final List<FrostlakeParser.SelectItemContext> read = itemsHoldingAntiJoins(reference, body, clause);
            final Map<String, Table> relations = read.isEmpty() ? null : tablesOf(clause);
            if (relations == null) {
                continue;
            }
            final RuntimeException refused =
                CorrelationPlanJudgement.ofTables(executor, body, clause, relations).antiJoinItemRefusal(read);
            if (refused != null) {
                return refused;
            }
        }
        return null;
    }

    /** The items of a derived table's select that hold an anti-join and that the statement reads. */
    private List<FrostlakeParser.SelectItemContext> itemsHoldingAntiJoins(
            final FrostlakeParser.TableReferenceContext reference, final FrostlakeParser.SelectStatementContext body,
            final FrostlakeParser.SelectClauseContext clause) {
        final List<FrostlakeParser.SelectItemContext> holding = new ArrayList<>();
        for (final FrostlakeParser.SelectItemContext item : clause.selectList().selectItem()) {
            final List<ParserRuleContext> found = new ArrayList<>();
            NullableAntiJoins.collect(item, found);
            if (!found.isEmpty()) {
                holding.add(item);
            }
        }
        final Set<String> names = holding.isEmpty() ? null : UnreadColumnPruning.namesRead(reference, body);
        if (names == null) {
            return holding;   // the statement reads a column without naming it: a star reads them all
        }
        final List<FrostlakeParser.SelectItemContext> read = new ArrayList<>();
        for (final FrostlakeParser.SelectItemContext item : holding) {
            // The column list a reference writes renames the items, so each of them may be read.
            final String name = reference.identifierList() != null ? null : UnreadColumnPruning.nameOf(item);
            if (name == null || names.contains(name.toUpperCase(Locale.ROOT))) {
                read.add(item);
            }
        }
        return read;
    }

    /** The catalog tables a select reads by the names it gives them, upper-cased; null where it reads anything else. */
    private Map<String, Table> tablesOf(final FrostlakeParser.SelectClauseContext clause) {
        if (clause.tableExpression() == null) {
            return null;
        }
        final Map<String, Table> tables = new LinkedHashMap<>();
        for (final FrostlakeParser.TableReferenceContext reference : references(clause.tableExpression())) {
            if (!CorrelationPlanJudgement.plainTable(reference)) {
                return null;
            }
            final Table table = executor.statisticsTable(reference.tableSource());
            if (table == null || !table.isCatalogResident()) {
                return null;
            }
            final String[] parts = ParseTreeText.qualifiedNameParts(reference.tableSource().tableQualifiedName());
            final String name = reference.aliasName() != null ? ParseTreeText.getIdentifier(reference.aliasName())
                : reference.nonJoinKeywordIdentifier() != null
                    ? SqlIdentifiers.canonicalText(reference.nonJoinKeywordIdentifier().getText())
                    : parts[parts.length - 1];
            tables.put(name.toUpperCase(Locale.ROOT), table);
        }
        return tables;
    }
}
