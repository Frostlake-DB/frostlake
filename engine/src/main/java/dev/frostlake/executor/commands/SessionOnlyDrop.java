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

import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.StatementSession;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;

/**
 * Whether a DROP TABLE changes nothing but what its own session reaches, so that it may drop the table while other
 * sessions' statements go on reading the catalog (see {@code ScriptedRequest#publish(boolean)}): the table is the
 * session's own temporary one, no table every session shares holds its name or is hidden under it - dropping the
 * temporary table would uncover that one - and no other table holds a foreign key on it.
 */
public final class SessionOnlyDrop {

    private SessionOnlyDrop() {
    }

    /**
     * Whether a statement names, as it begins, a temporary table of the session's own to drop. A name that cannot be
     * read through - one written as IDENTIFIER(...), a schema that is not there - is taken to name none.
     *
     * @param ctx      the statement
     * @param executor the executor running it
     * @return true for a DROP TABLE of such a table
     */
    public static boolean named(final FrostlakeParser.DropStatementContext ctx, final QueryExecutor executor) {
        if (ctx.TABLE() == null || ctx.ICEBERG() != null || ctx.EVENT() != null || ctx.DYNAMIC() != null
                || ctx.objectName() == null || ctx.objectName().identifierArgument() != null
                || ctx.objectName().KW_IDENTIFIER_OPEN() != null || StatementSession.current() == null) {
            return false;
        }
        try {
            final Catalog catalog = executor.getCatalog();
            final String[] parts = catalog.withoutAccount(executor.resolveObjectNameParts(ctx.objectName()), 3);
            final String database = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
            final String schemaName = parts.length >= 2 ? parts[parts.length - 2] : catalog.getCurrentSchema();
            if (database == null || schemaName == null) {
                return false;
            }
            return catalog.getDatabase(database).getSchema(schemaName).holdsOwnTable(parts[parts.length - 1]);
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * @param ctx      the statement
     * @param catalog  the catalog
     * @param database the table's database
     * @param schema   its schema
     * @param table    the table the statement resolved
     * @return whether the statement changes its own session's part of the catalog alone
     */
    static boolean holds(final FrostlakeParser.DropStatementContext ctx, final Catalog catalog, final String database,
                         final Schema schema, final Table table) {
        if (ctx.ICEBERG() != null || ctx.EVENT() != null || !table.isSessionTemporary()
                || !table.getCreatedInSession().equals(StatementSession.current())) {
            return false;
        }
        if (schema.heldTable(table.getName()) != null || schema.shadowedTable(table.getName()) != null) {
            return false;
        }
        return !new ForeignKeyDependents(catalog).referenced(database, schema, table);
    }
}
