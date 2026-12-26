/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.executor.commands;

import dev.frostlake.executor.ChangeTrackedQuery;
import dev.frostlake.executor.ClusteringKeySpelling;
import dev.frostlake.executor.ConditionalDdlOutcome;
import dev.frostlake.executor.DynamicTableColumns;
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.executor.SqlStringLiterals;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.executor.WarehouseReference;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.CreationGrants;
import dev.frostlake.metastore.FutureGrants;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableColumn;
import dev.frostlake.metastore.model.Initialize;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.RelationKind;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CREATE INTERACTIVE TABLE with a TARGET_LAG (documented): an interactive table that refreshes itself within that lag,
 * with the standard warehouse WAREHOUSE names, which such a table must have, and for its first refresh the one
 * INITIALIZATION_WAREHOUSE names. It is kept as a dynamic table marked interactive, so it is refreshed by the
 * schedule, by ALTER INTERACTIVE TABLE … REFRESH and after a restart as any dynamic table is.
 */
final class InteractiveDynamicTables {

    static final String TARGET_LAG = "TARGET_LAG";
    static final String WAREHOUSE = "WAREHOUSE";
    static final String INITIALIZATION_WAREHOUSE = "INITIALIZATION_WAREHOUSE";

    /** What CREATE INTERACTIVE TABLE takes for its automatic refresh, beside a table's properties. */
    private static final Set<String> PROPERTIES = new HashSet<>(Arrays.asList(TARGET_LAG, WAREHOUSE,
        INITIALIZATION_WAREHOUSE));

    private final DDLCommandHandler ddl;
    private final CreateRelationalHandler dynamicTables;
    private final CreateTableHandler tables;
    private final QueryExecutor queryExecutor;
    private final Catalog catalog;

    InteractiveDynamicTables(final DDLCommandHandler ddl, final CreateRelationalHandler dynamicTables,
                             final CreateTableHandler tables, final QueryExecutor queryExecutor) {
        this.ddl = ddl;
        this.dynamicTables = dynamicTables;
        this.tables = tables;
        this.queryExecutor = queryExecutor;
        this.catalog = queryExecutor.getCatalog();
    }

    /** Whether a property's name, canonical, is one of the automatic refresh's. */
    static boolean isProperty(final String name) {
        return PROPERTIES.contains(name);
    }

    /** Whether a CREATE makes an interactive table that refreshes itself: one written with a TARGET_LAG. */
    static boolean createsOne(final FrostlakeParser.CreateStatementContext ctx) {
        return ctx.INTERACTIVE() != null && ctx.TABLE() != null && written(ctx).containsKey(TARGET_LAG);
    }

    /** The automatic refresh's properties a CREATE INTERACTIVE TABLE writes, by canonical name; each stands once. */
    private static Map<String, FrostlakeParser.TableTailOptionContext> written(
            final FrostlakeParser.CreateStatementContext ctx) {
        final Map<String, FrostlakeParser.TableTailOptionContext> found = new HashMap<>();
        for (final FrostlakeParser.TableTailOptionContext tail : ctx.tableTailOption()) {
            if (tail.propertyName() == null) {
                continue;
            }
            final String name = SqlIdentifiers.canonicalText(tail.propertyName().getText());
            if (isProperty(name) && found.put(name, tail) != null) {
                throw new RuntimeException(SqlCompilationError.duplicateProperty(name));
            }
        }
        return found;
    }

    /**
     * Judges the automatic refresh's properties before anything the statement names is looked for, but the warehouses
     * they name: a TARGET_LAG is a time of a minute or more and needs a WAREHOUSE, and a warehouse is a standard one
     * (documented).
     *
     * @param ctx     the CREATE INTERACTIVE TABLE statement
     * @param catalog the catalog
     */
    static void requireRefreshProperties(final FrostlakeParser.CreateStatementContext ctx, final Catalog catalog) {
        final Map<String, FrostlakeParser.TableTailOptionContext> written = written(ctx);
        if (written.containsKey(TARGET_LAG)) {
            lag(written.get(TARGET_LAG));
            if (!written.containsKey(WAREHOUSE)) {
                throw new RuntimeException(SqlCompilationError.of("Missing option(s): [WAREHOUSE]"));
            }
        }
        for (final String name : Arrays.asList(WAREHOUSE, INITIALIZATION_WAREHOUSE)) {
            if (written.containsKey(name)) {
                warehouse(written.get(name), name, catalog);
            }
        }
    }

    /** The lag as it is kept. A number with no unit is seconds (documented). */
    private static String lag(final FrostlakeParser.TableTailOptionContext tail) {
        final FrostlakeParser.CopyOptionValueContext value = tail.copyOptionValue();
        if (value != null && value.STRING_LITERAL() != null) {
            final String text = SqlStringLiterals.decode(value.STRING_LITERAL().getText()).trim();
            final String lag = TargetLag.parses(text + " seconds") ? text + " seconds" : text;
            if (TargetLag.parses(lag)) {
                return TargetLag.canonicalize(lag);
            }
        }
        throw new RuntimeException(SqlCompilationError.invalidValueForParameter(valueText(tail), TARGET_LAG));
    }

    private static String valueText(final FrostlakeParser.TableTailOptionContext tail) {
        final ParserRuleContext value = tail.copyOptionValue() != null ? tail.copyOptionValue()
            : tail.tablePropertyConstant() != null ? tail.tablePropertyConstant() : tail.parenOptionList();
        return tail.copyOptionValue() != null && tail.copyOptionValue().STRING_LITERAL() != null
            ? SqlStringLiterals.decode(tail.copyOptionValue().STRING_LITERAL().getText()) : value.getText();
    }

    /** The warehouse a property names, which is there and is no interactive one. */
    private static String warehouse(final FrostlakeParser.TableTailOptionContext tail, final String property,
                                    final Catalog catalog) {
        final FrostlakeParser.CopyOptionValueContext value = tail.copyOptionValue();
        // A warehouse named by a text is the one of exactly that name, as a dynamic table's is.
        final String[] parts = value == null ? null : value.STRING_LITERAL() != null
            ? new String[] {SqlStringLiterals.decode(value.STRING_LITERAL().getText())}
            : value.qualifiedName() == null ? null : ParseTreeText.qualifiedNameParts(value.qualifiedName());
        if (parts == null || parts.length != 1) {
            throw new RuntimeException(SqlCompilationError.invalidValueForParameter(valueText(tail), property));
        }
        WarehouseReference.require(catalog, parts[0]);
        if (catalog.getWarehouseExact(parts[0]).isInteractive()) {
            throw new RuntimeException(SqlCompilationError.of("Invalid operation CREATE INTERACTIVE TABLE: an"
                + " interactive table is refreshed with a standard warehouse, not an interactive warehouse."));
        }
        return parts[0];
    }

    /**
     * Creates the table, its first refresh run as the CREATE runs. OR REPLACE replaces an interactive table of either
     * kind, or a table, of the name once the new one's first refresh has run, so a query that fails leaves the old
     * one standing.
     *
     * @param ctx         the statement
     * @param ifNotExists whether it says IF NOT EXISTS
     * @return null
     */
    Object create(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        refuseUnkeptClauses(ctx);
        final String[] parts = catalog.withoutAccount(queryExecutor.resolveObjectNameParts(ctx.objectName()), 3);
        final Schema schema = catalog.requireOwningSchema(QualifiedName.of(parts));
        final String name = parts[parts.length - 1];
        final boolean orReplace = ctx.or_replace() != null;
        final boolean overDynamic = holds(schema, name);
        final Table replaced = overDynamic ? null : schema.tableExact(name);
        if (!overDynamic) {
            schema.rejectNameHeldByOtherKind(name, RelationKind.TABLE, false);
            if (replaced != null && replaced.getIcebergMetadata() != null) {
                throw new RuntimeException(SqlCompilationError.of("Object '" + SqlIdentifiers.spellCanonical(name)
                    + "' already exists as ICEBERG_TABLE"));
            }
        }
        if (!orReplace && (overDynamic || replaced != null)) {
            if (ifNotExists) {
                ConditionalDdlOutcome.createSkipped();
                return null;
            }
            DDLCommandHandler.refuseTakenName(true, true, parts);
        }
        if (orReplace) {
            queryExecutor.requireOwnershipToReplace(overDynamic ? "DYNAMIC_TABLE" : "TABLE", parts);
        }
        ddl.checkCreatePrivilege(Privilege.CREATE_INTERACTIVE_TABLE, schema);

        final Map<String, FrostlakeParser.TableTailOptionContext> written = written(ctx);
        final String query = ddl.getOriginalText(ctx.selectStatement());
        final DynamicTable table = new DynamicTable(name, query, lag(written.get(TARGET_LAG)),
            warehouse(written.get(WAREHOUSE), WAREHOUSE, catalog));
        table.setInteractive(true);
        if (written.containsKey(INITIALIZATION_WAREHOUSE)) {
            table.setInitializationWarehouse(warehouse(written.get(INITIALIZATION_WAREHOUSE),
                INITIALIZATION_WAREHOUSE, catalog));
        }
        final List<TableColumn> typed = ctx.columnList() == null ? null
            : ddl.getColumnParser().parseColumnList(ctx.columnList());
        table.setDeclaredColumns(declaredColumns(ctx, typed));
        table.setTransient(schema.isTransientObject());
        final FrostlakeParser.ClusterByClauseContext key = CreateTableHandler.tailClusterBy(ctx).get(0);
        table.setClusterKeys(ClusteringKeySpelling.keys(key.expressionList()),
            ClusteringKeySpelling.written(key.clusterKeyOrder(), key.expressionList()));
        final List<FrostlakeParser.CommentClauseContext> comments = CreateTableHandler.tailComments(ctx);
        if (!comments.isEmpty()) {
            table.setComment(ddl.extractComment(comments.get(0)));
        }
        recordCreateText(ctx, table, key, comments);
        final CreationGrants grants = FutureGrants.ofNew(catalog, "DYNAMIC_TABLE", schema, name);
        table.setOwner(grants.owner());
        table.setLastDdlBy(catalog.currentUserForDdl());
        InlineTags.applyFrom(table, ctx.tableTailOption(), queryExecutor);
        AttachedContacts.applyFrom(null, ctx.tableTailOption(), catalog);

        dynamicTables.initialRefresh(ctx, table, schema, query, Initialize.ON_CREATE);
        attachColumnClauses(ctx, typed, table);
        table.setLastRefreshedTime(StatementClock.instant());

        if (overDynamic) {
            schema.dropDynamicTable(name);
        } else if (replaced != null) {
            tables.dropReplaced(schema.getDatabaseName(), schema, replaced, null, false);
        }
        schema.addDynamicTable(table);
        grants.apply();
        for (final Table read : ChangeTrackedQuery.trackedTables(catalog, ctx.selectStatement())) {
            read.setChangeTracking(true);
        }
        return null;
    }

    /** Refuses a clustering key that reads a column the table has not, before the first refresh runs. */
    static void requireKey(final FrostlakeParser.CreateStatementContext ctx, final DynamicTable table) {
        ClusterKeyValidation.requireResolvable(CreateTableHandler.clusterExpressions(ctx),
            new Table(table.getName(), table.getResolvedColumns(), false, false));
    }

    /** Whether a schema holds an interactive table that refreshes itself under a name. */
    static boolean holds(final Schema schema, final String name) {
        return schema != null && schema.hasDynamicTable(name) && schema.getDynamicTable(name).isInteractive();
    }

    /** Refuses the clauses a table that refreshes itself keeps nothing of here, rather than reading past them. */
    private static void refuseUnkeptClauses(final FrostlakeParser.CreateStatementContext ctx) {
        for (final FrostlakeParser.TableTailOptionContext tail : ctx.tableTailOption()) {
            final String clause = tail.rowAccessPolicyClause() != null ? "ROW ACCESS POLICY"
                : tail.aggregationPolicyClause() != null ? "AGGREGATION POLICY"
                : tail.joinPolicyClause() != null ? "JOIN POLICY"
                : tail.PRIVACY() != null ? "PRIVACY POLICY"
                : tail.lifecycle != null ? "STORAGE LIFECYCLE POLICY"
                : tail.copyGrants() != null ? "COPY GRANTS" : null;
            if (clause != null) {
                throw unsupported(clause);
            }
        }
        if (ctx.columnList() == null) {
            return;
        }
        for (final FrostlakeParser.ColumnOrConstraintContext element : ctx.columnList().columnOrConstraint()) {
            if (element.columnDef() == null || element.columnDef().virtualColumnClause() != null) {
                throw unsupported("constraints");
            }
            for (final FrostlakeParser.ColumnConstraintContext constraint : element.columnDef().columnConstraint()) {
                if (constraint.NULL() == null && constraint.tagList() == null && constraint.POLICY() == null) {
                    throw unsupported("constraints");
                }
            }
        }
    }

    private static RuntimeException unsupported(final String clause) {
        return new RuntimeException("Unsupported feature '" + clause + " of an interactive table with a TARGET_LAG'.");
    }

    /** The columns the statement names before the key, with the types and the comments it gives them. */
    private static List<DynamicTableColumn> declaredColumns(final FrostlakeParser.CreateStatementContext ctx,
                                                            final List<TableColumn> typed) {
        final List<DynamicTableColumn> declared = new ArrayList<>();
        if (typed != null) {
            for (final TableColumn column : typed) {
                declared.add(new DynamicTableColumn(column.getName(), column.getDataType(), column.getComment()));
            }
        } else if (ctx.columnListOptional() != null) {
            for (final FrostlakeParser.NamePartContext named : ctx.columnListOptional().namePart()) {
                declared.add(new DynamicTableColumn(ParseTreeText.namePartText(named), null, null));
            }
        }
        DynamicTableColumns.requireDistinct(declared);
        return declared;
    }

    /** Attaches the policies, the tags and the NOT NULL of a typed column list to the columns the query resolved to. */
    private void attachColumnClauses(final FrostlakeParser.CreateStatementContext ctx, final List<TableColumn> typed,
                                     final DynamicTable table) {
        if (typed == null) {
            return;
        }
        final List<TableColumn> resolved = table.getResolvedColumns();
        for (int i = 0; i < typed.size() && i < resolved.size(); i++) {
            final TableColumn from = typed.get(i);
            final TableColumn to = resolved.get(i);
            to.setMaskingPolicyName(from.getMaskingPolicyName());
            to.setMaskingPolicyArguments(from.getMaskingPolicyArguments());
            to.setProjectionPolicyName(from.getProjectionPolicyName());
            to.setNullable(from.isNullable());
            for (final FrostlakeParser.ColumnConstraintContext constraint
                    : ctx.columnList().columnOrConstraint(i).columnDef().columnConstraint()) {
                if (constraint.tagList() != null) {
                    InlineTags.apply(to, constraint.tagList(), queryExecutor);
                }
            }
        }
    }

    /**
     * Keeps the CREATE as SHOW INTERACTIVE TABLES prints it: a dynamic table's statement (documented: the stored text
     * is written with DYNAMIC TABLE), the name, the column list, the key and the comment as written.
     */
    private static void recordCreateText(final FrostlakeParser.CreateStatementContext ctx, final DynamicTable table,
                                         final FrostlakeParser.ClusterByClauseContext key,
                                         final List<FrostlakeParser.CommentClauseContext> comments) {
        final CharStream input = ctx.getStart().getInputStream();
        final Token word = ctx.INTERACTIVE().getSymbol();
        final StringBuilder head = new StringBuilder();
        head.append(input.getText(Interval.of(ctx.getStart().getStartIndex(), word.getStartIndex() - 1)))
            .append("DYNAMIC").append(input.getText(Interval.of(word.getStopIndex() + 1,
                ctx.objectName().getStart().getStartIndex() - 1)));
        final int nameFrom = head.length();
        head.append(textOf(input, ctx.objectName()));
        final int nameTo = head.length();
        if (ctx.columnList() != null) {
            head.append(" (").append(textOf(input, ctx.columnList())).append(')');
        } else if (ctx.columnListOptional() != null) {
            head.append(' ').append(textOf(input, ctx.columnListOptional()));
        }
        head.append(' ').append(textOf(input, key));
        if (!comments.isEmpty()) {
            head.append(' ').append(textOf(input, comments.get(0)));
        }
        table.setCreateText(head.toString(), nameFrom, nameTo);
        final Token as = ((TerminalNode) ctx.getChild(ctx.children.indexOf(ctx.selectStatement()) - 1)).getSymbol();
        table.setBodyText(input.getText(Interval.of(as.getStartIndex(),
            ctx.selectStatement().getStop().getStopIndex())));
    }

    private static String textOf(final CharStream input, final ParserRuleContext rule) {
        return input.getText(Interval.of(rule.getStart().getStartIndex(), rule.getStop().getStopIndex()));
    }
}
