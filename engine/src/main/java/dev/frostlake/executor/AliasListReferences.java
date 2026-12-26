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

import dev.frostlake.functions.table.Flatten;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.View;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.WritableToken;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * References to a relation's own column names behind the names an alias column list gives them (live-verified). Under
 * the relation's alias a column still answers to the name it has in its source, and that name is asked first:
 *
 * <pre>
 *   SELECT s.column1 FROM VALUES (1) s (x)                  1
 *   SELECT s.k FROM t s (x, y)                              the column K of t
 *   SELECT s.column2 FROM VALUES (1, 2) s (column2, z)      2, the source's second column and not the list's first
 * </pre>
 *
 * Written without the alias only the list's names resolve. A statement that writes such a reference is read with the
 * list's name of the same column in its place, an item that is the reference alone keeping its name.
 */
final class AliasListReferences {

    /** Stands for a select item that has no name, which no reference spells. */
    private static final String NAMELESS = "\0";

    private final QueryExecutor executor;
    private final ParserRuleContext statement;
    private final FrostlakeParser.WithClauseContext with;
    /** The common table expressions computed around the statement, or null. */
    private final Map<String, ResultSet> scope;
    /** Where each replaced name starts, with what to write; in the order they are written. */
    private final List<TextEdit> edits = new ArrayList<>();

    private AliasListReferences(final QueryExecutor executor, final ParserRuleContext statement,
                                final FrostlakeParser.WithClauseContext with, final Map<String, ResultSet> scope) {
        this.executor = executor;
        this.statement = statement;
        this.with = with;
        this.scope = scope;
    }

    /**
     * A query with the references of its own FROM clauses to renamed columns read by the names they were given.
     *
     * @param query    the query
     * @param scope    the common table expressions computed around it, or null
     * @param executor the engine's query executor
     * @return the query to run: {@code query} itself where it writes no such reference
     */
    static FrostlakeParser.SelectStatementContext read(final FrostlakeParser.SelectStatementContext query,
                                                       final Map<String, ResultSet> scope,
                                                       final QueryExecutor executor) {
        AliasListReferences references = null;
        for (final FrostlakeParser.SelectOperandContext operand : query.selectOperand()) {
            final FrostlakeParser.SelectClauseContext clause = operand.selectClause();
            if (clause == null || clause.tableExpression() == null || !writesAList(clause.tableExpression())) {
                continue;
            }
            if (references == null) {
                references = new AliasListReferences(executor, query, query.withClause(), scope);
            }
            final List<AliasListedRelation> listed = references.relationsOf(clause.tableExpression());
            references.collect(clause, listed, false);
            if (query.selectOperand().size() == 1 && query.orderByClause() != null) {
                references.collect(query.orderByClause(), listed, false);
            }
        }
        return references == null || references.edits.isEmpty() ? query
            : references.placed(executor.parseSelectStatement(references.text()));
    }

    /**
     * An UPDATE, a DELETE or a MERGE with the references to the renamed columns of what it reads beside its target
     * read by the names they were given.
     *
     * @param written  the statement
     * @param executor the engine's query executor
     * @return the statement to run: {@code written} itself where it writes no such reference
     */
    static FrostlakeParser.DmlStatementContext read(final FrostlakeParser.DmlStatementContext written,
                                                    final QueryExecutor executor) {
        final ParserRuleContext judged = written.mergeStatement() != null ? written.mergeStatement()
            : written.updateStatement() != null ? written.updateStatement() : written.deleteStatement();
        if (judged == null || !writesAList(judged)) {
            return written;
        }
        final AliasListReferences references = new AliasListReferences(executor, written, null, null);
        references.collect(judged, written.mergeStatement() != null
            ? references.relationOf(written.mergeStatement()) : references.relationsOf(judged), false);
        if (references.edits.isEmpty()) {
            return written;
        }
        // The line at the end keeps the tree apart from that of the same text written by a user, whose places are its own.
        return references.placed(
            executor.parseScript(references.text() + " \n ").flowChain(0).statement(0).dmlStatement());
    }

    /** Whether a FROM clause, or a statement's sources, give a relation an alias column list. */
    private static boolean writesAList(final ParseTree node) {
        if (node instanceof FrostlakeParser.TableReferenceContext
                && ((FrostlakeParser.TableReferenceContext) node).identifierList() != null
                || node instanceof FrostlakeParser.TableSourceContext
                    && ((FrostlakeParser.TableSourceContext) node).columnListOptional() != null
                || node instanceof FrostlakeParser.MergeStatementContext
                    && ((FrostlakeParser.MergeStatementContext) node).identifierList() != null) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final ParseTree child = node.getChild(i);
            if (holdsRelations(child) && writesAList(child)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a node of a FROM clause may hold a relation of it: an item, a join, a parenthesized group. */
    private static boolean holdsRelations(final ParseTree node) {
        return node instanceof FrostlakeParser.TableReferenceContext
            || node instanceof FrostlakeParser.TableSourceContext
            || node instanceof FrostlakeParser.JoinClauseContext;
    }

    /** The relations of a FROM clause, or of a statement's sources, that carry an alias column list. */
    private List<AliasListedRelation> relationsOf(final ParseTree from) {
        final List<AliasListedRelation> found = new ArrayList<>();
        addRelations(from, found);
        return found;
    }

    private void addRelations(final ParseTree node, final List<AliasListedRelation> into) {
        if (node instanceof FrostlakeParser.TableReferenceContext) {
            final FrostlakeParser.TableReferenceContext reference = (FrostlakeParser.TableReferenceContext) node;
            final FrostlakeParser.TableSourceContext source = reference.tableSource();
            final List<String> listed = listOf(reference);
            final String key = source.columnListOptional() != null && reference.aliasName() == null
                && reference.nonJoinKeywordIdentifier() == null
                ? ParseTreeText.getIdentifier(source.identifier()) : SourceColumnNames.keyOf(source);
            if (listed != null && key != null && reference.pivotClause() == null && reference.unpivotClause() == null
                    && reference.matchRecognizeClause() == null) {
                into.add(new AliasListedRelation(key, listed, source));
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (holdsRelations(node.getChild(i))) {
                addRelations(node.getChild(i), into);
            }
        }
    }

    /** The names an item's alias column list gives, or null where it has none. */
    private static List<String> listOf(final FrostlakeParser.TableReferenceContext reference) {
        if (reference.identifierList() != null) {
            return namesOf(reference.identifierList());
        }
        final FrostlakeParser.ColumnListOptionalContext inside = reference.tableSource().columnListOptional();
        if (inside == null) {
            return null;
        }
        final List<String> names = new ArrayList<>();
        for (final FrostlakeParser.NamePartContext name : inside.namePart()) {
            names.add(ParseTreeText.namePartText(name));
        }
        return names;
    }

    private static List<String> namesOf(final FrostlakeParser.IdentifierListContext list) {
        final List<String> names = new ArrayList<>();
        for (final FrostlakeParser.IdentifierContext name : list.identifier()) {
            names.add(ParseTreeText.getIdentifier(name));
        }
        return names;
    }

    private List<AliasListedRelation> relationOf(final FrostlakeParser.MergeStatementContext merge) {
        final FrostlakeParser.IdentifierContext alias = merge.identifier(merge.identifier().size() - 1);
        return Collections.singletonList(new AliasListedRelation(ParseTreeText.getIdentifier(alias),
            namesOf(merge.identifierList()), merge.mergeSource()));
    }

    /**
     * Collects the references to rename under a node. A nested query that names a relation of its own by the same
     * alias reads that one, and a derived table that is no LATERAL reads none of the relations beside it.
     *
     * @param node   the node
     * @param listed the relations in scope that carry a list
     * @param item   whether the node is a select item's value, parentheses aside: a reference standing there names it
     */
    private void collect(final ParseTree node, final List<AliasListedRelation> listed, final boolean item) {
        if (listed.isEmpty()) {
            return;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            rename(((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName(), listed, item);
            return;
        }
        if (node instanceof FrostlakeParser.PriorExprContext) {
            rename(((FrostlakeParser.PriorExprContext) node).qualifiedName(), listed, false);
            return;
        }
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            final List<AliasListedRelation> seen = withoutOwn((FrostlakeParser.SelectStatementContext) node, listed);
            for (int i = 0; i < node.getChildCount(); i++) {
                collect(node.getChild(i), seen, false);
            }
            return;
        }
        if (node instanceof FrostlakeParser.TableSourceContext
                && ((FrostlakeParser.TableSourceContext) node).selectStatement() != null
                && ((FrostlakeParser.TableReferenceContext) node.getParent()).LATERAL() == null
                && !joinedLaterally(node.getParent())) {
            return;
        }
        if (node instanceof FrostlakeParser.ExprItemContext) {
            final FrostlakeParser.ExprItemContext value = (FrostlakeParser.ExprItemContext) node;
            final boolean unnamed = SelectItemAccessors.getItemAlias(value) == null;
            final FrostlakeParser.ExpressionContext sole = SelectItemAccessors.getItemValueExpr(value) == null ? null
                : SelectItemAccessors.unwrapParens(SelectItemAccessors.getItemValueExpr(value));
            if (unnamed && sole instanceof FrostlakeParser.QualifiedNameExprContext) {
                collect(sole, listed, true);
                if (!edits.isEmpty() && edits.get(edits.size() - 1).of(sole)) {
                    final String[] parts = ParseTreeText.qualifiedNameParts(
                        ((FrostlakeParser.QualifiedNameExprContext) sole).qualifiedName());
                    edits.add(TextEdit.after(value, " AS " + SqlIdentifiers.spellCanonical(parts[1])));
                }
                return;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), listed, false);
        }
    }

    /** Whether a FROM item is joined by a JOIN LATERAL. */
    private static boolean joinedLaterally(final ParseTree reference) {
        return reference.getParent() instanceof FrostlakeParser.JoinClauseContext
            && ((FrostlakeParser.JoinClauseContext) reference.getParent()).LATERAL() != null;
    }

    /** The relations a nested query still sees: those whose alias no relation of its own FROM clauses carries. */
    private static List<AliasListedRelation> withoutOwn(final FrostlakeParser.SelectStatementContext nested,
                                                        final List<AliasListedRelation> listed) {
        final Set<String> own = new HashSet<>();
        for (final FrostlakeParser.SelectOperandContext operand : nested.selectOperand()) {
            if (operand.selectClause() != null && operand.selectClause().tableExpression() != null) {
                addKeys(operand.selectClause().tableExpression(), own);
            }
        }
        final List<AliasListedRelation> seen = new ArrayList<>();
        for (final AliasListedRelation relation : listed) {
            if (!own.contains(relation.getKey())) {
                seen.add(relation);
            }
        }
        return seen;
    }

    private static void addKeys(final ParseTree node, final Set<String> into) {
        if (node instanceof FrostlakeParser.TableSourceContext) {
            into.add(SourceColumnNames.keyOf((FrostlakeParser.TableSourceContext) node));
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (holdsRelations(node.getChild(i))) {
                addKeys(node.getChild(i), into);
            }
        }
    }

    /** Notes the list's name for a reference {@code <alias>.<source name>} to a renamed column. */
    private void rename(final FrostlakeParser.QualifiedNameContext written, final List<AliasListedRelation> listed,
                        final boolean item) {
        final String[] parts = ParseTreeText.qualifiedNameParts(written);
        if (parts.length != 2) {
            return;
        }
        for (final AliasListedRelation relation : listed) {
            if (!relation.getKey().equals(parts[0])) {
                continue;
            }
            final int listedAt = relation.getListed().indexOf(parts[1]);
            if (!relation.isRead()) {
                relation.setNames(namesOf(relation.getSource()));
            }
            if (relation.getNames() == null && listedAt < 0) {
                relation.setNames(plannedNames(relation.getSource()));
            }
            final List<String> names = relation.getNames();
            final int at = names == null ? -1 : names.indexOf(parts[1]);
            if (at < 0 || at == listedAt || at >= relation.getListed().size()
                    || names.lastIndexOf(parts[1]) != at) {
                return;
            }
            final String given = relation.getListed().get(at);
            if (relation.getListed().indexOf(given) == relation.getListed().lastIndexOf(given)) {
                edits.add(TextEdit.over(written.namePart(0), SqlIdentifiers.spellCanonical(given),
                    item ? written.getParent() : null));
            }
            return;
        }
    }

    /** The names a source's columns have in it, in order, told without planning it; null where that does not tell. */
    private List<String> namesOf(final ParserRuleContext written) {
        if (written instanceof FrostlakeParser.MergeSourceContext) {
            if (written instanceof FrostlakeParser.MergeSourceTableContext) {
                final FrostlakeParser.ObjectNameContext name =
                    ((FrostlakeParser.MergeSourceTableContext) written).objectName();
                return name == null ? null : storedNames(executor.resolveObjectName(name));
            }
            if (written instanceof FrostlakeParser.MergeSourceValuesContext) {
                return numbered(((FrostlakeParser.MergeSourceValuesContext) written).valueTupleList().valueTuple(0)
                    .valueList().booleanExpr().size());
            }
            return projectedNames(((FrostlakeParser.MergeSourceSubqueryContext) written).selectStatement());
        }
        final FrostlakeParser.TableSourceContext source = (FrostlakeParser.TableSourceContext) written;
        if (source.selectStatement() != null) {
            return projectedNames(source.selectStatement());
        }
        if (source.VALUES() != null) {
            return numbered(ValueTuples.of(source).get(0).valueList().booleanExpr().size());
        }
        if (source.FLATTEN() != null) {
            return namesOfColumns(Flatten.columns());
        }
        if (source.tableQualifiedName() == null) {
            return null;
        }
        final String[] parts = ParseTreeText.qualifiedNameParts(source.tableQualifiedName());
        if (parts.length == 1) {
            if (with != null) {
                for (final FrostlakeParser.CteDefinitionContext definition : with.cteDefinition()) {
                    if (parts[0].equals(ParseTreeText.namePartText(definition.nameStartPart()))) {
                        return definition.columnListOptional() != null ? null
                            : projectedNames(definition.selectStatement());
                    }
                }
            }
            if (scope != null && scope.get(parts[0]) != null) {
                return namesOfColumns(scope.get(parts[0]).getColumns());
            }
        }
        return storedNames(ParseTreeText.getQualifiedName(source.tableQualifiedName()));
    }

    private static List<String> numbered(final int width) {
        final List<String> names = new ArrayList<>();
        for (int i = 1; i <= width; i++) {
            names.add("COLUMN" + i);
        }
        return names;
    }

    private static List<String> namesOfColumns(final List<ResultSetColumn> columns) {
        final List<String> names = new ArrayList<>();
        for (final ResultSetColumn column : columns) {
            names.add(column.getName());
        }
        return names;
    }

    /** The names a query's first operand projects, null where one of its items is a star. */
    private static List<String> projectedNames(final FrostlakeParser.SelectStatementContext query) {
        if (query.selectOperand().isEmpty()) {
            return null;
        }
        final FrostlakeParser.SelectOperandContext first = query.selectOperand(0);
        if (first.selectClause() == null) {
            return first.selectStatement() == null ? null : projectedNames(first.selectStatement());
        }
        final List<String> names = new ArrayList<>();
        for (final FrostlakeParser.SelectItemContext item : first.selectClause().selectList().selectItem()) {
            if (!(item instanceof FrostlakeParser.ExprItemContext)) {
                return null;
            }
            final String alias = SelectItemAccessors.getItemAlias(item);
            final FrostlakeParser.ExpressionContext value = SelectItemAccessors.getItemValueExpr(item);
            final FrostlakeParser.ExpressionContext sole = value == null ? null
                : SelectItemAccessors.unwrapParens(value);
            if (alias != null) {
                names.add(alias);
            } else if (sole instanceof FrostlakeParser.QualifiedNameExprContext) {
                final String[] parts = ParseTreeText.qualifiedNameParts(
                    ((FrostlakeParser.QualifiedNameExprContext) sole).qualifiedName());
                names.add(parts[parts.length - 1]);
            } else {
                names.add(NAMELESS);
            }
        }
        return names;
    }

    /** The names of the table or the view a name reads in the catalog, or null. */
    private List<String> storedNames(final String name) {
        final String found = executor.searchPathQualified(name);
        List<TableColumn> columns = null;
        try {
            final Table table = executor.getCatalog().resolveTable(found);
            columns = table.getColumns();
        } catch (final RuntimeException notATable) {
            try {
                final View view = executor.getCatalog().resolveView(found);
                columns = view == null ? null : view.getResolvedColumns();
            } catch (final RuntimeException notAView) {
                return null;
            }
        }
        if (columns == null) {
            return null;
        }
        final List<String> names = new ArrayList<>();
        for (final TableColumn column : columns) {
            names.add(column.getName());
        }
        return names;
    }

    /** The names a source's columns have in it as a query over it alone plans them, or null where it does not. */
    private List<String> plannedNames(final ParserRuleContext source) {
        final List<TableColumn> planned;
        try {
            planned = executor.resolveRelationShape((with == null ? "" : ParseTreeText.getOriginalText(with) + " ")
                + "SELECT * FROM " + ParseTreeText.getOriginalText(source), null);
        } catch (final RuntimeException unplanned) {
            return null;
        }
        if (planned == null) {
            return null;
        }
        final List<String> names = new ArrayList<>();
        for (final TableColumn column : planned) {
            if (!column.isHiddenFromStar()) {
                names.add(column.getName());
            }
        }
        return names;
    }

    /**
     * The statement read again with every word at the line and position it was written at, which a refusal names: a
     * name given in the place of a longer or a shorter one moves nothing behind it.
     */
    private <T extends ParserRuleContext> T placed(final T read) {
        final Token start = statement.getStart();
        final int from = start.getStartIndex();
        final int to = statement.getStop().getStopIndex();
        final String original = start.getInputStream().getText(Interval.of(from, to));
        final int moved = read.getStart().getStartIndex() - from;
        place(read, new WrittenPlaces(original, from, moved, start.getLine(), start.getCharPositionInLine(), edits));
        return read;
    }

    private static void place(final ParseTree node, final WrittenPlaces places) {
        if (node instanceof TerminalNode) {
            final Token token = ((TerminalNode) node).getSymbol();
            if (token instanceof WritableToken && token.getStartIndex() >= 0) {
                places.place((WritableToken) token);
            }
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            place(node.getChild(i), places);
        }
    }

    /** The statement as it is read: its text with every edit made, standing at the line and position it stood at. */
    private String text() {
        final Token start = statement.getStart();
        final int from = start.getStartIndex();
        final int to = statement.getStop().getStopIndex();
        final StringBuilder read = new StringBuilder();
        for (int line = 1; line < start.getLine(); line++) {
            read.append('\n');
        }
        for (int i = 0; i < start.getCharPositionInLine(); i++) {
            read.append(' ');
        }
        int at = from;
        for (final TextEdit edit : edits) {
            if (edit.getFrom() > at) {
                read.append(start.getInputStream().getText(Interval.of(at, edit.getFrom() - 1)));
            }
            read.append(edit.getText());
            at = edit.getTo() + 1;
        }
        return at > to ? read.toString()
            : read.append(start.getInputStream().getText(Interval.of(at, to))).toString();
    }
}
