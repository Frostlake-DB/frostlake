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

import dev.frostlake.config.AccountIdentity;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

/** INFORMATION_SCHEMA.SHARES: the shares SHOW SHARES lists, in the same columns (documented). */
public final class ShareRows {

    private ShareRows() {
    }

    /**
     * The view.
     *
     * @param executor the executor whose account's shares are read
     * @param shape    the view's columns, with no rows
     * @return the rows
     */
    public static ResultSet view(final QueryExecutor executor, final ResultSet shape) {
        final Catalog catalog = executor.getCatalog();
        final ResultSet shares = new ResultSet(shape.getColumns());
        for (final Row row : new ShareCommandHandler(catalog, AccountIdentity.of(executor.getEngineConfig())).rows()) {
            shares.addRow(row);
        }
        return shares;
    }
}
