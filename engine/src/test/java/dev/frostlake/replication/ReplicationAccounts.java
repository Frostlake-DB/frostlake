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
package dev.frostlake.replication;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.ResultSet;

/**
 * Accounts for the replication tests: engines of one process, each with an organization, an account name and a
 * locator of its own, and the reading of a statement's answer on one of them. The statements name accounts and
 * change databases' replication, so they run on engines of their own and are never sent to an account: every answer
 * asserted through {@link #assertEngineAnswer} is the engine's, not known to be an account's.
 */
final class ReplicationAccounts {

    private ReplicationAccounts() {
    }

    /**
     * The configuration of an account.
     *
     * @param organization the organization's name
     * @param account      the account's name
     * @param locator      the account's locator
     * @return the configuration
     */
    static EngineConfig config(final String organization, final String account, final String locator) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_ORGANIZATION_NAME, organization);
        config.setProperty(EngineConfig.PROP_ACCOUNT_NAME, account);
        config.setProperty(EngineConfig.PROP_ACCOUNT_ID, locator);
        return config;
    }

    /**
     * An engine that is an account.
     *
     * @param organization the organization's name
     * @param account      the account's name
     * @param locator      the account's locator
     * @return the engine
     */
    static DatabaseEngine account(final String organization, final String account, final String locator) {
        return new DatabaseEngine(config(organization, account, locator));
    }

    /**
     * A statement's answer on an engine: its rows, each cell after a bar and the rows apart by {@code ;;}, every
     * moment masked, or its refusal on one line.
     *
     * @param engine the engine
     * @param sql    the statement
     * @return the answer
     */
    static String answer(final DatabaseEngine engine, final String sql) {
        try {
            final ResultSet rs = engine.executeQuery(sql);
            final StringBuilder out = new StringBuilder();
            boolean firstRow = true;
            while (rs.next()) {
                if (!firstRow) {
                    out.append(" ;; ");
                }
                firstRow = false;
                for (int c = 0; c < rs.getColumnCount(); c++) {
                    out.append(c == 0 ? "" : "|").append(String.valueOf(rs.getValue(c)).replace("\n", " | "));
                }
            }
            return out.toString().replaceAll("\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z", "<TS>");
        } catch (final RuntimeException refused) {
            return "REFUSED " + String.valueOf(refused.getMessage()).replace("\n", " | ");
        }
    }

    /**
     * Asserts a statement reads on an engine as the engine reads it today, where an account's own answer is not
     * known to be the same.
     *
     * @param expected the answer
     * @param engine   the engine
     * @param sql      the statement
     */
    static void assertEngineAnswer(final String expected, final DatabaseEngine engine, final String sql) {
        assertEquals(expected, answer(engine, sql), sql);
    }
}
