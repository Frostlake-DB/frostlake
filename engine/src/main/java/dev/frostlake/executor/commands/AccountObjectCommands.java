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
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;

/** The way to the handlers of the account's objects this package keeps to itself. */
public final class AccountObjectCommands {

    private final Catalog catalog;
    private final QueryExecutor queryExecutor;

    /**
     * @param catalog       the catalog
     * @param queryExecutor the executor
     */
    public AccountObjectCommands(final Catalog catalog, final QueryExecutor queryExecutor) {
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
    }

    /**
     * Runs a CREATE EXTERNAL LISTING or an ALTER LISTING.
     *
     * @param ctx the statement
     * @return its status
     */
    public ResultSet listing(final FrostlakeParser.AccountObjectStatementContext ctx) {
        final ListingCommandHandler listings = new ListingCommandHandler(catalog, queryExecutor);
        return ctx.CREATE() != null ? listings.create(ctx) : listings.alter(ctx);
    }
}
