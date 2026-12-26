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

import dev.frostlake.functions.AggregateFunction;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.functions.HigherOrderFunctionNames;
import dev.frostlake.functions.window.WindowFunctionNames;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.TagMaskingPolicies;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.InformationSchemaViews;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.View;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.StorageEngine;

import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Whether an incremental dynamic table's query answers the same rows for as long as its inputs' rows stay: the
 * question a refresh asks before it finds no new data without reading the query. Each input's rows are followed by
 * its micro-partitions (a table's last write, a dynamic table's refreshes); this class judges everything else the
 * answer could depend on, and names what it does depend on beside the rows.
 *
 * <p>A query is repeatable when all of this holds, through the views it reads:
 * <ul>
 *   <li>every relation it names is a stored table, a view or a dynamic table, read as it is now: no stream, no
 *       materialized, external, Iceberg or event table, no INFORMATION_SCHEMA view, no AT, BEFORE or CHANGES, no
 *       SAMPLE, and no name a common table expression shares with a relation;</li>
 *   <li>every other FROM item is a subquery, a VALUES list, FLATTEN, SPLIT_TO_TABLE or STRTOK_SPLIT_TO_TABLE, inside
 *       TABLE(…) or not: no stage, no directory table, no other table function, no IDENTIFIER(…), no result of an
 *       earlier statement;</li>
 *   <li>every function it calls is one the engine builds in and answers from its arguments alone: none that reads
 *       the clock, the session, a sequence, a stage or a key (the context, file and encryption functions), none
 *       that draws (RANDOM, RANDSTR, UNIFORM, NORMAL, ZIPF, UUID_STRING, SEQ1 … SEQ8), no SYSTEM$ function, no
 *       function a user or a function pack defines, and no call under a qualified name;</li>
 *   <li>it writes no word that reads the session or a sequence without a call - CURRENT_DATE, CURRENT_USER,
 *       LOCALTIME, s.NEXTVAL -, no session variable and no bind;</li>
 *   <li>no table, view or dynamic table it reads carries a row access, aggregation, join, privacy, masking or
 *       projection policy, a tag's masking policy included: a policy's body reads what no input's partitions
 *       tell.</li>
 * </ul>
 *
 * <p>For such a query {@link #definitions} lists what its answer depends on beside its inputs' rows: each view's
 * text and each table's columns, in the order the query reads them. A refresh keeps the list, and the next one
 * reads the query again when the list differs - a view redefined, a column added - or when there is none.
 */
final class RepeatableRefreshQuery {

    /** How deep views reading views are followed. */
    private static final int MAX_DEPTH = 32;
    /** The words that read the clock or a sequence where they stand, called or not. */
    private static final Set<String> MOVING_WORDS = Set.of("NEXTVAL", "LOCALTIME", "LOCALTIMESTAMP", "SYSDATE",
        "SYSTIMESTAMP", "GETDATE");
    /** The built-in functions outside the context, file and encryption families whose value is drawn per call. */
    private static final Set<String> DRAWS = Set.of("RANDOM", "RANDSTR", "UNIFORM", "NORMAL", "ZIPF", "UUID_STRING",
        "SEQ1", "SEQ2", "SEQ4", "SEQ8");
    /** The table functions that answer rows from their arguments alone. */
    private static final Set<String> ROW_FUNCTIONS = Set.of("FLATTEN", "SPLIT_TO_TABLE", "STRTOK_SPLIT_TO_TABLE");
    /** Where the engine's own functions live. */
    private static final String BUILT_IN_PACKAGE = "dev.frostlake.functions";

    private final Catalog catalog;
    private final FunctionRegistry functions;
    private final StorageEngine storage;
    private final StringBuilder definitions = new StringBuilder();
    private final Set<String> views = new HashSet<>();

    private RepeatableRefreshQuery(final Catalog catalog, final FunctionRegistry functions,
                                   final StorageEngine storage) {
        this.catalog = catalog;
        this.functions = functions;
        this.storage = storage;
    }

    /**
     * What a dynamic table's query depends on beside its inputs' rows, where it is repeatable.
     *
     * @param catalog      the catalog
     * @param functions    the functions, which tell a built-in from a user's
     * @param storage      the storage, which holds the rows of the tables the tracking follows
     * @param database     the database the query's bare names are read in
     * @param schema       the schema they are read in
     * @param dynamicTable the dynamic table
     * @return the definitions the query read, or null where a refresh must read the query again
     */
    static String definitions(final Catalog catalog, final FunctionRegistry functions, final StorageEngine storage,
                              final String database, final String schema, final DynamicTable dynamicTable) {
        final String home = dynamicTable.getDefinitionDatabase() != null ? dynamicTable.getDefinitionDatabase()
            : database;
        final String homeSchema = dynamicTable.getDefinitionDatabase() != null ? dynamicTable.getDefinitionSchema()
            : schema;
        final FrostlakeParser.SelectStatementContext query = ChangeTrackedQuery.query(dynamicTable);
        if (query == null) {
            return null;
        }
        final RepeatableRefreshQuery judged = new RepeatableRefreshQuery(catalog, functions, storage);
        try {
            return judged.repeatable(query, home, homeSchema, 0) ? judged.definitions.toString() : null;
        } catch (final RuntimeException unread) {
            // A name that no longer resolves, a body that no longer parses: the refresh itself tells why.
            return null;
        }
    }

    /**
     * Whether an expression answers from the row it is given alone, the same value each time: it holds no subquery
     * and nothing a repeatable query may not call or write.
     *
     * @param expression the expression
     * @param functions  the functions, which tell a built-in from a user's
     * @return whether computing it for a row has no effect but its value
     */
    static boolean answersFromItsRow(final ParseTree expression, final FunctionRegistry functions) {
        return new RepeatableRefreshQuery(null, functions, null).rowLocal(expression);
    }

    private boolean rowLocal(final ParseTree node) {
        if (node instanceof TerminalNode) {
            return repeatableWord((TerminalNode) node);
        }
        if (readsSession(node) || node instanceof FrostlakeParser.SelectStatementContext
                || node instanceof FrostlakeParser.FunctionNameContext
                    && !repeatableCall((FrostlakeParser.FunctionNameContext) node)) {
            return false;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!rowLocal(node.getChild(i))) {
                return false;
            }
        }
        return true;
    }

    /** Whether one query, the dynamic table's or a view's, is repeatable, its definitions noted as they are read. */
    private boolean repeatable(final FrostlakeParser.SelectStatementContext query, final String database,
                               final String schema, final int depth) {
        if (depth >= MAX_DEPTH || database == null || schema == null) {
            return false;
        }
        final Set<String> ctes = new HashSet<>();
        QueryExecutor.collectCteNames(query, ctes);
        return walk(query, database, schema, ctes, depth);
    }

    private boolean walk(final ParseTree node, final String database, final String schema, final Set<String> ctes,
                         final int depth) {
        if (node instanceof TerminalNode) {
            return repeatableWord((TerminalNode) node);
        }
        if (readsSession(node)) {
            return false;
        }
        if (node instanceof FrostlakeParser.TableReferenceContext
                && ((FrostlakeParser.TableReferenceContext) node).sampleClause() != null) {
            return false;
        }
        if (node instanceof FrostlakeParser.TableSourceContext
                && !repeatableSource((FrostlakeParser.TableSourceContext) node, database, schema, ctes, depth)) {
            return false;
        }
        if (node instanceof FrostlakeParser.FunctionNameContext
                && !repeatableCall((FrostlakeParser.FunctionNameContext) node)) {
            return false;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!walk(node.getChild(i), database, schema, ctes, depth)) {
                return false;
            }
        }
        return true;
    }

    /** Whether a word is none that reads the clock, the session or a sequence where it stands. */
    private static boolean repeatableWord(final TerminalNode word) {
        final int type = word.getSymbol().getType();
        if (type == FrostlakeParser.SESSION_VAR_REF || type == FrostlakeParser.QUESTION) {
            return false;
        }
        final String text = word.getText().toUpperCase(Locale.ROOT);
        return !text.startsWith("CURRENT_") && !MOVING_WORDS.contains(text);
    }

    /** Whether an expression reads the session, a bind, a stage or a name made when the statement runs. */
    private static boolean readsSession(final ParseTree node) {
        return node instanceof FrostlakeParser.SystemFuncExprContext
            || node instanceof FrostlakeParser.SystemStreamHasDataExprContext
            || node instanceof FrostlakeParser.SystemUserTaskCancelExprContext
            || node instanceof FrostlakeParser.CurrentTimestampExprContext
            || node instanceof FrostlakeParser.CurrentDateExprContext
            || node instanceof FrostlakeParser.CurrentTimeExprContext
            || node instanceof FrostlakeParser.CurrentUserExprContext
            || node instanceof FrostlakeParser.SessionVarExprContext
            || node instanceof FrostlakeParser.BindVarExprContext
            || node instanceof FrostlakeParser.PositionalBindExprContext
            || node instanceof FrostlakeParser.StageReferenceExprContext
            || node instanceof FrostlakeParser.OpenedIdentifierExprContext
            || node instanceof FrostlakeParser.AnonymousCallExprContext
            || node instanceof FrostlakeParser.InstanceMethodCallExprContext;
    }

    /** Whether one FROM item is a relation the tracking follows, or rows made from the query's own values. */
    private boolean repeatableSource(final FrostlakeParser.TableSourceContext source, final String database,
                                     final String schema, final Set<String> ctes, final int depth) {
        if (source.TABLE() != null && source.expression() != null) {
            // TABLE(FLATTEN(…)) and the like: the call's arguments are walked with the rest.
            final FrostlakeParser.FunctionNameContext called = firstCall(source.expression());
            final String[] parts = called == null ? null : ParseTreeText.functionNameParts(called);
            return parts != null && parts.length == 1 && ROW_FUNCTIONS.contains(parts[0].toUpperCase(Locale.ROOT));
        }
        if (source.TABLE() != null || source.DIRECTORY() != null || source.stageRef() != null
                || source.STRING_LITERAL() != null || source.KW_IDENTIFIER_REF() != null
                || source.openedIdentifierReference() != null || source.POSITIONAL_PARAMETER() != null
                || source.timeTravelClause() != null) {
            return false;
        }
        if (source.tableFunctionExpr() != null) {
            final String[] parts = ParseTreeText.functionNameParts(source.tableFunctionExpr().functionName());
            return parts != null && parts.length == 1 && ROW_FUNCTIONS.contains(parts[0].toUpperCase(Locale.ROOT));
        }
        if (source.tableQualifiedName() != null) {
            return repeatableRelation(source.tableQualifiedName(), database, schema, ctes, depth);
        }
        // A subquery, a VALUES list, FLATTEN or a group of joins: what they hold is walked.
        return source.selectStatement() != null || source.VALUES() != null || source.FLATTEN() != null
            || source.tableReference() != null;
    }

    /** The name of the first call an expression holds, in the order it is written, or null. */
    private static FrostlakeParser.FunctionNameContext firstCall(final ParseTree node) {
        if (node instanceof FrostlakeParser.FunctionNameContext) {
            return (FrostlakeParser.FunctionNameContext) node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final FrostlakeParser.FunctionNameContext found = firstCall(node.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Whether a relation named is one whose rows the tracking follows, its definition noted. */
    private boolean repeatableRelation(final FrostlakeParser.TableQualifiedNameContext name, final String database,
                                       final String schema, final Set<String> ctes, final int depth) {
        final String[] parts = catalog.withoutAccount(ParseTreeText.qualifiedNameParts(name), 3);
        final String relationDatabase = parts.length == 3 ? parts[0] : database;
        final String relationSchema = parts.length >= 2 ? parts[parts.length - 2] : schema;
        final String relation = parts[parts.length - 1];
        final Database holder = catalog.databaseExact(relationDatabase);
        final Schema container = holder == null ? null : holder.schemaExact(relationSchema);
        final boolean cte = ctes.contains(ParseTreeText.getQualifiedName(name).toUpperCase(Locale.ROOT));
        if (container == null) {
            return cte;
        }
        final String full = container.getDatabaseName() + "." + container.getName() + "." + relation;
        if (container.hasViewExact(relation)) {
            return !cte && repeatableView(container.getView(relation), full, relationDatabase, relationSchema, depth);
        }
        final Table table = container.tableExact(relation);
        if (table != null) {
            return !cte && repeatableTable(table, full);
        }
        if (container.hasDynamicTable(relation)) {
            final DynamicTable upstream = container.getDynamicTable(relation);
            if (cte || catalog.isTagMaskingInUse() || masked(upstream.getResolvedColumns())) {
                return false;
            }
            definitions.append("D ").append(full).append(' ').append(upstream.getCreatedTime()).append('\n');
            // Its rows are followed by its partitions, whatever its query calls; what its query names tells which
            // dynamic tables stand behind it, which a refresh of this one refreshes first.
            if (views.add("D " + full)) {
                named(ChangeTrackedQuery.query(upstream), upstream.getDefinitionDatabase() != null
                    ? upstream.getDefinitionDatabase() : container.getDatabaseName(),
                    upstream.getDefinitionDatabase() != null ? upstream.getDefinitionSchema() : container.getName(),
                    depth + 1);
            }
            return true;
        }
        // A common table expression's own name; any other name is a stream, a materialized view or nothing at all.
        return cte && !container.hasMaterializedView(relation) && !container.hasStream(relation);
    }

    /**
     * Notes the relations a dynamic table behind the query names, through the views and the dynamic tables it reads
     * in turn: which of them there are, not what they call.
     */
    private void named(final ParseTree node, final String database, final String schema, final int depth) {
        if (node == null || depth >= MAX_DEPTH) {
            return;
        }
        if (node instanceof FrostlakeParser.TableSourceContext
                && ((FrostlakeParser.TableSourceContext) node).tableQualifiedName() != null) {
            final String[] parts = catalog.withoutAccount(ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.TableSourceContext) node).tableQualifiedName()), 3);
            final String relation = parts[parts.length - 1];
            final Database holder = catalog.databaseExact(parts.length == 3 ? parts[0] : database);
            final Schema container = holder == null ? null
                : holder.schemaExact(parts.length >= 2 ? parts[parts.length - 2] : schema);
            final String full = container == null ? relation
                : container.getDatabaseName() + "." + container.getName() + "." + relation;
            if (container != null && container.hasViewExact(relation)) {
                final View view = container.getView(relation);
                definitions.append("v ").append(full).append(' ').append(view.getCreatedTime()).append('\n')
                    .append(view.getDefinition()).append('\n');
                if (views.add("v " + full) && !InformationSchemaViews.isSystemView(view)) {
                    named(ChangeTrackedQuery.body(view), container.getDatabaseName(), container.getName(), depth + 1);
                }
            } else if (container != null && container.hasDynamicTable(relation)) {
                final DynamicTable upstream = container.getDynamicTable(relation);
                definitions.append("d ").append(full).append(' ').append(upstream.getCreatedTime()).append('\n');
                if (views.add("D " + full)) {
                    named(ChangeTrackedQuery.query(upstream), upstream.getDefinitionDatabase() != null
                        ? upstream.getDefinitionDatabase() : container.getDatabaseName(),
                        upstream.getDefinitionDatabase() != null ? upstream.getDefinitionSchema()
                            : container.getName(), depth + 1);
                }
            } else {
                definitions.append("r ").append(full).append('\n');
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            named(node.getChild(i), database, schema, depth);
        }
    }

    private boolean repeatableView(final View view, final String full, final String database, final String schema,
                                   final int depth) {
        if (InformationSchemaViews.isSystemView(view) || view.hasRowAccessPolicy() || view.hasAggregationPolicy()
                || view.hasJoinPolicy() || view.hasPrivacyPolicy() || catalog.isTagMaskingInUse()
                || view.hasResolvedColumns() && masked(view.getResolvedColumns())) {
            return false;
        }
        final FrostlakeParser.SelectStatementContext body = ChangeTrackedQuery.body(view);
        if (body == null) {
            return false;
        }
        definitions.append("V ").append(full).append(' ').append(view.getCreatedTime()).append('\n')
            .append(view.getOriginalDdl()).append('\n').append(view.getDefinition()).append('\n');
        // A view read twice is judged once: its text stands in the definitions already.
        return !views.add(full) || repeatable(body, database, schema, depth + 1);
    }

    private boolean repeatableTable(final Table table, final String full) {
        if (table.isEventTable() || table.getExternalMetadata() != null || table.getIcebergMetadata() != null
                || table.hasRowAccessPolicy() || table.hasAggregationPolicy() || table.hasJoinPolicy()
                || table.hasPrivacyPolicy() || table.getQualifiedName() == null
                || !storage.hasTable(table.getQualifiedName()) || masked(table.getColumns())) {
            return false;
        }
        definitions.append("T ").append(full).append(' ').append(table.getCreatedTime());
        for (final TableColumn column : table.getColumns()) {
            if (!TagMaskingPolicies.of(catalog, table, column).isEmpty()) {
                return false;
            }
            definitions.append(' ').append(column.getName()).append(':').append(column.getDataType());
        }
        definitions.append('\n');
        return true;
    }

    /** Whether a column list carries a masking or a projection policy of its own. */
    private static boolean masked(final Iterable<TableColumn> columns) {
        if (columns == null) {
            return false;
        }
        for (final TableColumn column : columns) {
            if (column.getMaskingPolicyName() != null || column.hasProjectionPolicy()) {
                return true;
            }
        }
        return false;
    }

    /** Whether a call's name is a built-in function's that answers from its arguments alone. */
    private boolean repeatableCall(final FrostlakeParser.FunctionNameContext called) {
        if (called.KW_IDENTIFIER_REF() != null || called.systemFunctionName() != null) {
            return false;
        }
        if (called.identifier().isEmpty()) {
            // LIKE, RLIKE and INSERT called as functions.
            return true;
        }
        final String[] parts = ParseTreeText.functionNameParts(called);
        if (parts == null || parts.length != 1) {
            return false;
        }
        final String name = parts[0].toUpperCase(Locale.ROOT);
        if (name.startsWith("SYSTEM$") || DRAWS.contains(name)) {
            return false;
        }
        if (ROW_FUNCTIONS.contains(name)) {
            return true;
        }
        final BuiltInFunction scalar = functions.getFunction(name);
        if (scalar != null) {
            return answersFromArguments(scalar.getClass());
        }
        if (functions.hasBuiltInAggregateFunction(name)) {
            final AggregateFunction aggregate = functions.getAggregateFunction(name);
            return aggregate != null && answersFromArguments(aggregate.getClass());
        }
        return WindowFunctionNames.handles(name) || HigherOrderFunctionNames.contains(name);
    }

    /** Whether a function's class is one of the engine's own outside the families that read more than arguments. */
    private static boolean answersFromArguments(final Class<?> function) {
        final String home = function.getPackageName();
        return home.startsWith(BUILT_IN_PACKAGE) && !home.endsWith(".context") && !home.endsWith(".file")
            && !home.endsWith(".crypto");
    }
}
