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

import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.IcebergTableMetadata;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.StringType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Interactive tables: a table created from a query with CREATE INTERACTIVE TABLE, clustered by a key, which a
 * session reads as any table. Its rows are stored as an ordinary table's; the kind is kept for SHOW INTERACTIVE
 * TABLES, the {@code is_interactive} cell of SHOW TABLES and the statements such a table refuses: of the statements
 * that change rows only INSERT OVERWRITE writes one (documented). Only the static kind is made here: one that
 * refreshes itself, written with a TARGET_LAG, is refused as a feature.
 */
final class InteractiveTables {

    private InteractiveTables() {
    }

    /**
     * Judges a CREATE INTERACTIVE TABLE before anything it names is looked for: it is written with a query and a
     * clustering key, it is not created from an interactive warehouse (documented), and it takes no OR ALTER, no
     * transience of its own and no automatic refresh.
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
            if (tail.propertyName() == null) {
                continue;
            }
            final String name = tail.propertyName().getText().toUpperCase(Locale.ROOT);
            if ("TARGET_LAG".equals(name) || "WAREHOUSE".equals(name) || "INITIALIZATION_WAREHOUSE".equals(name)) {
                throw new RuntimeException("Unsupported feature '" + name + " of an interactive table'.");
            }
        }
        if (!clustered) {
            throw new RuntimeException(SqlCompilationError.of(
                "Invalid operation CREATE INTERACTIVE TABLE: an interactive table requires a CLUSTER BY clause."));
        }
        if (InteractiveWarehouses.sessionIsIn(catalog)) {
            throw new RuntimeException(SqlCompilationError.of("Invalid operation CREATE INTERACTIVE TABLE: an"
                + " interactive table is created with a standard warehouse, not an interactive warehouse."));
        }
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
        if (name.size() > 3 || !placeable(catalog, name) || !catalog.hasTableAsWritten(name)) {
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
        return SqlCompilationError.of("Invalid operation " + verb + " on table '" + table.getName()
            + "': it is an interactive table.");
    }

    /**
     * Refuses an ALTER TABLE that adds a column to an interactive table or drops one of its columns (documented):
     * its columns are its query's. A rename, a comment and the policies are taken as a table's are.
     *
     * @param table  the table altered
     * @param action the ALTER TABLE action
     */
    static void refuseColumnChange(final Table table, final FrostlakeParser.TableActionContext action) {
        if (!table.isInteractive()) {
            return;
        }
        if (action.ADD() != null && action.columnDef() != null) {
            throw new RuntimeException(refusal("ADD COLUMN", table));
        }
        // A DROP that names columns and is none of the other DROP forms, as the statement itself is read.
        if (action.DROP() != null && action.ALTER() == null && action.CONSTRAINT() == null
                && action.CLUSTERING() == null && action.PRIMARY() == null && action.UNIQUE() == null
                && action.FOREIGN() == null && action.ROW() == null && !action.identifier().isEmpty()) {
            throw new RuntimeException(refusal("DROP COLUMN", table));
        }
    }

    /**
     * ALTER INTERACTIVE TABLE … REFRESH | SUSPEND | RESUME. The three act on an interactive table that refreshes
     * itself and are not supported for a static one (documented), which is the only kind there is here; a table that
     * is not interactive is refused as a table of another type.
     *
     * @param ctx      the ALTER statement
     * @param ifExists whether a missing table is forgiven
     * @param executor the executor, which resolves the name
     */
    static void alter(final FrostlakeParser.AlterStatementContext ctx, final boolean ifExists,
                      final QueryExecutor executor) {
        final Catalog catalog = executor.getCatalog();
        final QualifiedName name = QualifiedName.of(catalog.withoutAccount(
            executor.resolveObjectNameParts(ctx.objectName()), 3));
        if (ifExists && !catalog.requireOwningSchema(name).hasTable(name.last())) {
            return;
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
     * the interactive listing reports (documented). The cells of an automatic refresh are null, as a static
     * interactive table's are.
     *
     * @param tableListing the SHOW TABLES listing of the scope
     * @return the interactive tables' listing
     */
    static ResultSet listing(final ResultSet tableListing) {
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
            rows.add(new Row(Arrays.asList(cell(tableListing, row, "created_on"), cell(tableListing, row, "name"),
                cell(tableListing, row, "database_name"), cell(tableListing, row, "schema_name"),
                key, cell(tableListing, row, "rows"),
                cell(tableListing, row, "bytes"), cell(tableListing, row, "owner"), null, null,
                cell(tableListing, row, "comment"), null, null, cell(tableListing, row, "owner_role_type"), null,
                null, null)));
        }
        return new ResultSet(columns, rows);
    }

    private static Object cell(final ResultSet listing, final Row row, final String column) {
        return row.getValue(listing.getColumnIndex(column));
    }
}
