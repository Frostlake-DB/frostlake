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
package dev.frostlake.executor.commands;

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.FutureGrants;
import dev.frostlake.metastore.StatementSession;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;

/**
 * Whether a CREATE TABLE changes nothing but what its own session reaches, so that it may create the table and
 * store its rows while other sessions' statements go on reading the catalog (see {@code ScriptedRequest#publish(boolean)}):
 * a session's temporary table, held apart from the tables every session shares.
 *
 * <p>It does where the statement writes nothing but the name and a query, or the name and plain columns, no table every session shares holds the
 * name or is hidden under it - such a table would be traded away for the length of the statement - no future grant
 * covers the new table, and no other table holds a foreign key on a table of the session's that it replaces. Any
 * other statement changes something another session reads.
 */
public final class SessionOnlyCreate {

    private SessionOnlyCreate() {
    }

    /**
     * Whether a statement creates a temporary table from nothing but a name and columns of a name and a type each:
     * no query, no source to copy, no option after the columns, and no column that carries a default, a key, a
     * policy, a tag, a check or an expression - each of which reaches an object other sessions share.
     *
     * @param ctx the statement
     * @return true for such a CREATE TEMPORARY TABLE
     */
    public static boolean plain(final FrostlakeParser.CreateStatementContext ctx) {
        if (ctx.TABLE() == null || ctx.TEMPORARY() == null && ctx.TEMP() == null && ctx.VOLATILE() == null) {
            return false;
        }
        if (ctx.AS() != null || ctx.selectStatement() != null || ctx.CLONE() != null || ctx.LIKE() != null
                || ctx.TEMPLATE() != null || ctx.DYNAMIC() != null || ctx.EVENT() != null || ctx.ICEBERG() != null
                || ctx.HYBRID() != null || ctx.EXTERNAL() != null || ctx.or_alter() != null
                || !ctx.tableTailOption().isEmpty() || ctx.columnList() == null) {
            return false;
        }
        for (final FrostlakeParser.ColumnOrConstraintContext element : ctx.columnList().columnOrConstraint()) {
            final FrostlakeParser.ColumnDefContext column = element.columnDef();
            if (column == null || column.virtualColumnClause() != null) {
                return false;
            }
            for (final FrostlakeParser.ColumnConstraintContext constraint : column.columnConstraint()) {
                if (constraint.NULL() == null || constraint.getChildCount() > 2) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * @param ctx       the statement
     * @param temporary whether it creates a temporary table
     * @param catalog   the catalog
     * @param database  the database the table is created in
     * @param schema    the schema it is created in
     * @param tableName the table's name
     * @return whether the statement changes its own session's part of the catalog alone
     */
    static boolean holds(final FrostlakeParser.CreateStatementContext ctx, final boolean temporary,
                         final Catalog catalog, final String database, final Schema schema,
                         final String tableName) {
        if (!temporary || StatementSession.current() == null) {
            return false;
        }
        if (!ctx.tableTailOption().isEmpty() || ctx.or_alter() != null) {
            return false;
        }
        final boolean fromQuery = ctx.AS() != null && ctx.selectStatement() != null && ctx.columnList() == null;
        if (!fromQuery && !plain(ctx)) {
            return false;
        }
        if (schema.heldTable(tableName) != null || schema.shadowedTable(tableName) != null) {
            return false;
        }
        if (FutureGrants.ofNew(catalog, "TABLE", schema, tableName).inheritsGrants()) {
            return false;
        }
        final Table replaced = ctx.or_replace() == null ? null : schema.tableExact(tableName);
        return replaced == null || replaced.isSessionTemporary()
            && !new ForeignKeyDependents(catalog).referenced(database, schema, replaced);
    }
}
