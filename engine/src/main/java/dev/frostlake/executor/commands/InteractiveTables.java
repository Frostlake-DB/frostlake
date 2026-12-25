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
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.SqlObject;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefreshRecord;
import dev.frostlake.metastore.model.IcebergTableMetadata;
import dev.frostlake.metastore.model.MaterializedView;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.StringType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Interactive tables: a table created from a query with CREATE INTERACTIVE TABLE, clustered by a key, which a
 * session reads as any table. Its rows are stored as an ordinary table's; the kind is kept for SHOW INTERACTIVE
 * TABLES, the {@code is_interactive} cell of SHOW TABLES and the statements such a table refuses: of the statements
 * that change rows only INSERT OVERWRITE writes one (documented). One written with a TARGET_LAG refreshes itself and
 * is kept as a dynamic table (see {@link InteractiveDynamicTables}); the listing and the statements here take both.
 */
final class InteractiveTables {

    private InteractiveTables() {
    }

    /**
     * Judges a CREATE INTERACTIVE TABLE before anything it names is looked for: it is written with a query and a
     * clustering key, it is not created from an interactive warehouse (documented), and it takes no OR ALTER and no
     * transience of its own. What it writes for an automatic refresh is judged here too.
     *
     * @param ctx     the CREATE statement
     * @param catalog the catalog
     */
    static void requireCreatable(final FrostlakeParser.CreateStatementContext ctx, final Catalog catalog) {
        if (ctx.INTERACTIVE() == null) {
            return;
        }
        if (ctx.or_alter() != null) {
            throw new RuntimeException("Unsupported feature 'CREATE OR ALTER INTERACTIVE TABLE'.");
        }
        if (ctx.AS() == null || ctx.selectStatement() == null || ctx.TEMPLATE() != null) {
            throw new RuntimeException(SqlCompilationError.of(
                "Invalid operation CREATE INTERACTIVE TABLE: an interactive table is created from a query, AS SELECT."));
        }
        boolean clustered = false;
        for (final FrostlakeParser.TableTailOptionContext tail : ctx.tableTailOption()) {
            clustered = clustered || tail.clusterByClause() != null;
        }
        if (!clustered) {
            throw new RuntimeException(SqlCompilationError.of(
                "Invalid operation CREATE INTERACTIVE TABLE: an interactive table requires a CLUSTER BY clause."));
        }
        if (InteractiveWarehouses.sessionIsIn(catalog)) {
            throw new RuntimeException(SqlCompilationError.of("Invalid operation CREATE INTERACTIVE TABLE: an"
                + " interactive table is created with a standard warehouse, not an interactive warehouse."));
        }
        InteractiveDynamicTables.requireRefreshProperties(ctx, catalog);
    }

    /**
     * Refuses a statement that changes the rows of a table that takes no such change: an Iceberg table an external
     * catalog manages, whose rows are not here, and an interactive table, unless the statement overwrites it. A
     * target that names no table, or one the statement resolves in a way of its own, is left to the statement.
     *
     * @param executor   the executor, which resolves the name
     * @param target     the statement's target, or null when it names none
     * @param verb       the statement, as the refusal names it
     * @param overwrites whether the statement replaces every row, which an interactive table takes
     */
    static void refuseChange(final QueryExecutor executor, final FrostlakeParser.ObjectNameContext target,
                             final String verb, final boolean overwrites) {
        if (target == null || target.qualifiedName() == null) {
            return;
        }
        final Catalog catalog = executor.getCatalog();
        final QualifiedName name = QualifiedName.of(executor.resolveObjectNameParts(target));
        if (name.size() > 3 || !placeable(catalog, name)) {
            return;
        }
        if (!catalog.hasTableAsWritten(name)) {
            if (!overwrites && InteractiveDynamicTables.holds(catalog.requireOwningSchema(name), name.last())) {
                throw new RuntimeException(refusal(verb, name.last()));
            }
            return;
        }
        final Table table = catalog.resolveTable(name);
        IcebergTableMetadata.requireReadable(table);
        if (table.isInteractive() && !overwrites) {
            throw new RuntimeException(refusal(verb, table));
        }
    }

    /** Whether the databases and schemas a name passes through are there, so that asking for its table refuses nothing. */
    private static boolean placeable(final Catalog catalog, final QualifiedName name) {
        if (name.size() == 3) {
            return catalog.hasDatabaseExact(name.part(0)) && catalog.databaseExact(name.part(0)).hasSchemaExact(name.part(1));
        }
        if (catalog.getCurrentDatabase() == null) {
            return false;
        }
        return name.size() == 1 ? catalog.getCurrentSchema() != null
            : catalog.databaseExact(catalog.getCurrentDatabase()).hasSchemaExact(name.part(0));
    }

    /** The refusal of a statement an interactive table does not take. */
    static String refusal(final String verb, final Table table) {
        return refusal(verb, table.getName());
    }

    /** {@link #refusal(String, Table)}, for an interactive table of a name. */
    static String refusal(final String verb, final String tableName) {
        return SqlCompilationError.of("Invalid operation " + verb + " on table '" + tableName
            + "': it is an interactive table.");
    }

    /**
     * Refuses a dynamic table, or a standard materialized view, whose query reads an interactive table, of either kind
     * and through a view too (documented).
     *
     * @param verb    the statement, as the refusal names it
     * @param catalog the catalog
     * @param query   the query, its bare names read in the session's schema
     */
    static void refuseAsSource(final String verb, final Catalog catalog,
                               final FrostlakeParser.SelectStatementContext query) {
        for (final SqlObject read : ChangeTrackedQuery.storedRelations(catalog, query)) {
            if (read instanceof Table && ((Table) read).isInteractive()
                    || read instanceof DynamicTable && ((DynamicTable) read).isInteractive()) {
                throw new RuntimeException(refusal(verb, read.getName()));
            }
            if (read instanceof MaterializedView && ((MaterializedView) read).isInteractive()) {
                throw new RuntimeException(SqlCompilationError.of("Invalid operation " + verb
                    + " on materialized view '" + read.getName() + "': it is an interactive materialized view."));
            }
        }
    }

    /**
     * An interactive materialized view is made over an interactive table alone (documented): any other table it reads
     * is refused, and a relation that is no table is left to the view's own judgement.
     *
     * @param catalog the catalog
     * @param query   the view's query, its bare names read in the session's schema
     */
    static void requireInteractiveSource(final Catalog catalog, final FrostlakeParser.SelectStatementContext query) {
        for (final SqlObject read : ChangeTrackedQuery.storedRelations(catalog, query)) {
            if (read instanceof Table && !((Table) read).isInteractive()) {
                throw new RuntimeException(SqlCompilationError.of("Invalid operation CREATE INTERACTIVE MATERIALIZED"
                    + " VIEW on table '" + read.getName() + "': it is not an interactive table."));
            }
        }
    }

    /** The interactive table that refreshes itself a query reads, or null when it reads none. */
    static DynamicTable refreshingSource(final Catalog catalog, final FrostlakeParser.SelectStatementContext query) {
        for (final SqlObject read : ChangeTrackedQuery.storedRelations(catalog, query)) {
            if (read instanceof DynamicTable && ((DynamicTable) read).isInteractive()) {
                return (DynamicTable) read;
            }
        }
        return null;
    }

    /** The column changes an interactive table refuses (see {@link #refuseColumnChange}), of a name. */
    static void refuseColumnChange(final String tableName, final FrostlakeParser.TableActionContext action) {
        if (action.ADD() != null && action.columnDef() != null) {
            throw new RuntimeException(refusal("ADD COLUMN", tableName));
        }
        // A DROP that names columns and is none of the other DROP forms, as the statement itself is read.
        if (action.DROP() != null && action.ALTER() == null && action.CONSTRAINT() == null
                && action.CLUSTERING() == null && action.PRIMARY() == null && action.UNIQUE() == null
                && action.FOREIGN() == null && action.ROW() == null && !action.identifier().isEmpty()) {
            throw new RuntimeException(refusal("DROP COLUMN", tableName));
        }
    }

    /**
     * Refuses an ALTER TABLE that adds a column to an interactive table or drops one of its columns (documented):
     * its columns are its query's. A rename, a comment and the policies are taken as a table's are.
     *
     * @param table  the table altered
     * @param action the ALTER TABLE action
     */
    static void refuseColumnChange(final Table table, final FrostlakeParser.TableActionContext action) {
        if (table.isInteractive()) {
            refuseColumnChange(table.getName(), action);
        }
    }

    /**
     * ALTER INTERACTIVE TABLE … REFRESH | SUSPEND | RESUME. The three act on an interactive table that refreshes
     * itself, as they do on a dynamic table and with the privileges they ask there, and are not supported for a
     * static one (documented); a table that is not interactive is refused as a table of another type.
     *
     * @param ctx      the ALTER statement
     * @param ifExists whether a missing table is forgiven
     * @param executor the executor, which resolves the name
     * @param ddl      the DDL handler, which operates a dynamic table
     * @return what a REFRESH answers, else null
     */
    static Object alter(final FrostlakeParser.AlterStatementContext ctx, final boolean ifExists,
                        final QueryExecutor executor, final DDLCommandHandler ddl) {
        final Catalog catalog = executor.getCatalog();
        final QualifiedName name = QualifiedName.of(catalog.withoutAccount(
            executor.resolveObjectNameParts(ctx.objectName()), 3));
        final Schema schema = catalog.requireOwningSchema(name);
        if (InteractiveDynamicTables.holds(schema, name.last())) {
            if (ctx.REFRESH() != null) {
                executor.requireRefresh(name.parts());
            } else {
                executor.requirePrivilege(Privilege.OPERATE, "DYNAMIC_TABLE", name.parts(), null);
            }
            final DynamicTable refreshing = schema.getDynamicTable(name.last());
            if (ctx.REFRESH() != null) {
                return ddl.refresh(schema, refreshing);
            }
            ddl.schedule(refreshing, ctx.RESUME() != null);
            refreshing.markDdl(catalog.currentUserForDdl());
            return null;
        }
        if (schema.hasDynamicTable(name.last())) {
            throw new RuntimeException(SqlCompilationError.objectOfOtherType("DYNAMIC_TABLE", "INTERACTIVE_TABLE"));
        }
        if (ifExists && !schema.hasTable(name.last())) {
            return null;
        }
        final Table table = catalog.resolveTable(name);
        if (!table.isInteractive()) {
            throw new RuntimeException(SqlCompilationError.objectOfOtherType("TABLE", "INTERACTIVE_TABLE"));
        }
        final String action = ctx.REFRESH() != null ? "REFRESH" : ctx.SUSPEND() != null ? "SUSPEND" : "RESUME";
        throw new RuntimeException(SqlCompilationError.of("Invalid operation " + action + " on table '"
            + table.getName() + "': it is a static interactive table."));
    }

    /**
     * SHOW INTERACTIVE TABLES: the interactive tables among a SHOW TABLES listing of the same scope, in the columns
     * the interactive listing reports (documented). The cells of an automatic refresh are null for a static
     * interactive table; for one that refreshes itself they tell its lag, its warehouse, the statement that made it
     * as a dynamic table's, whether it is scheduled, how its last refresh ended and the moment its data is of, and
     * the warehouse of its first refresh reads empty, as that refresh is over once the table is there.
     *
     * @param tableListing the SHOW TABLES listing of the scope
     * @param catalog      the catalog
     * @return the interactive tables' listing
     */
    static ResultSet listing(final ResultSet tableListing, final Catalog catalog) {
        final List<ResultSetColumn> columns = new ArrayList<>();
        columns.add(new ResultSetColumn("created_on", ShowResultHelpers.CREATED_ON));
        for (final String name : Arrays.asList("name", "database_name", "schema_name", "cluster_by")) {
            columns.add(new ResultSetColumn(name, StringType.VARCHAR));
        }
        columns.add(tableListing.getColumns().get(tableListing.getColumnIndex("rows")));
        columns.add(tableListing.getColumns().get(tableListing.getColumnIndex("bytes")));
        for (final String name : Arrays.asList("owner", "target_lag", "refresh_warehouse", "comment", "text",
                "scheduling_state", "owner_role_type", "initialization_warehouse", "last_completed_refresh_state")) {
            columns.add(new ResultSetColumn(name, StringType.VARCHAR));
        }
        columns.add(new ResultSetColumn("latest_data_timestamp", ShowResultHelpers.CREATED_ON));
        final int interactive = tableListing.getColumnIndex("is_interactive");
        final List<Row> rows = new ArrayList<>();
        for (final Row row : tableListing.getRows()) {
            if (!"Y".equals(row.getValue(interactive))) {
                continue;
            }
            // The key reads as written between its parentheses, without the ordering SHOW TABLES leads it with
            // (documented).
            final String listed = (String) cell(tableListing, row, "cluster_by");
            final String key = listed != null && listed.startsWith("LINEAR(") ? listed.substring(6) : listed;
            final DynamicTable refreshing = "Y".equals(cell(tableListing, row, "is_dynamic"))
                ? catalog.databaseExact((String) cell(tableListing, row, "database_name"))
                    .schemaExact((String) cell(tableListing, row, "schema_name"))
                    .getDynamicTable((String) cell(tableListing, row, "name")) : null;
            rows.add(new Row(Arrays.asList(cell(tableListing, row, "created_on"), cell(tableListing, row, "name"),
                cell(tableListing, row, "database_name"), cell(tableListing, row, "schema_name"),
                key, cell(tableListing, row, "rows"),
                cell(tableListing, row, "bytes"), cell(tableListing, row, "owner"),
                refreshing == null ? null : refreshing.getTargetLag(),
                refreshing == null ? null : refreshing.getWarehouse(),
                cell(tableListing, row, "comment"),
                refreshing == null ? null : refreshing.listedText(),
                refreshing == null ? null : refreshing.getSchedulingState(),
                cell(tableListing, row, "owner_role_type"), refreshing == null ? null : "",
                refreshing == null ? null : lastState(catalog, (String) cell(tableListing, row, "database_name"),
                    (String) cell(tableListing, row, "schema_name"), refreshing),
                refreshing == null ? null : ShowResultHelpers.createdOn(refreshing.getLastRefreshedTime()))));
        }
        return new ResultSet(columns, rows);
    }

    /** How the last refresh of a table that ended did. */
    private static String lastState(final Catalog catalog, final String database, final String schema,
                                    final DynamicTable table) {
        // A table that is there holds a refresh, one its history no longer tells of under this name included.
        String state = "SUCCEEDED";
        for (final DynamicTableRefreshRecord record : catalog.getDynamicTableRefreshHistory().records()) {
            if (record.getTable().equals(table.getName()) && record.getSchema().equals(schema)
                    && record.getDatabase().equals(database)) {
                state = record.getFailureCode() == null ? "SUCCEEDED" : "FAILED";
            }
        }
        return state;
    }

    private static Object cell(final ResultSet listing, final Row row, final String column) {
        return row.getValue(listing.getColumnIndex(column));
    }
}
