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

package dev.frostlake.session;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scoped query-history table functions, each listing QUERY_HISTORY's columns for one session, one user
 * or one warehouse — the caller's by default — and each reachable only under INFORMATION_SCHEMA.
 */
public class QueryHistoryScopedTest extends BaseDatabaseTest {

    private String one(final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        rs.next();
        return String.valueOf(rs.getValue(0));
    }

    /** BY_SESSION lists the caller's own statements. */
    @Test
    public void bySessionListsTheCallersStatements() {
        engine.execute("SELECT 'marker-by-session'");
        assertEquals("1", one("SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION()) "
            + "WHERE QUERY_TEXT = 'SELECT ''marker-by-session'''"));
        assertEquals("true", one("SELECT TO_VARCHAR(SESSION_ID) = CURRENT_SESSION() "
            + "FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION()) ORDER BY START_TIME DESC LIMIT 1"));
    }

    /** The session may be named, by argument name or by position, and an unknown one lists nothing. */
    @Test
    public void theSessionMayBeNamed() {
        assertEquals("true", one("SELECT COUNT(*) > 0 FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION("
            + "SESSION_ID => CURRENT_SESSION()::NUMBER))"));
        assertEquals("true", one("SELECT COUNT(*) > 0 FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION("
            + "CURRENT_SESSION()::NUMBER))"));
        assertEquals("0", one("SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION("
            + "SESSION_ID => 1))"));
    }

    /** RESULT_LIMIT caps it, as it caps QUERY_HISTORY. */
    @Test
    public void resultLimitCapsIt() {
        engine.execute("SELECT 1");
        engine.execute("SELECT 2");
        engine.execute("SELECT 3");
        assertEquals("2", one("SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION("
            + "RESULT_LIMIT => 2))"));
    }

    /** BY_USER lists the calling user's statements by default, takes the user by name or position, and no other's. */
    @Test
    public void byUserListsThatUsersStatements() {
        engine.execute("SELECT 'marker-by-user'");
        final String marked = ") WHERE QUERY_TEXT = 'SELECT ''marker-by-user'''";
        final String listing = "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_USER(";
        assertEquals("1", one(listing + ")" + marked));
        assertEquals("1", one(listing + "USER_NAME => CURRENT_USER())" + marked));
        assertEquals("1", one(listing + "CURRENT_USER())" + marked));
        assertEquals("0", one(listing + "USER_NAME => 'NO_SUCH_USER')" + marked));
    }

    /** BY_WAREHOUSE lists the statements the named warehouse ran, and none another one ran. */
    @Test
    public void byWarehouseListsThatWarehousesStatements() {
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS history_wh_a");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS history_wh_b");
        engine.execute("CREATE TABLE ran (a INT)");
        engine.execute("USE WAREHOUSE history_wh_a");
        engine.execute("INSERT INTO ran VALUES (1)");
        engine.execute("USE WAREHOUSE history_wh_b");
        engine.execute("INSERT INTO ran VALUES (2)");
        final String listing = "SELECT LISTAGG(QUERY_TEXT, '; ') FROM "
            + "TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_WAREHOUSE(";
        final String inserts = ")) WHERE QUERY_TEXT LIKE 'INSERT INTO ran%'";
        assertEquals("INSERT INTO ran VALUES (1)", one(listing + "WAREHOUSE_NAME => 'HISTORY_WH_A'" + inserts));
        assertEquals("INSERT INTO ran VALUES (2)", one(listing + "WAREHOUSE_NAME => 'HISTORY_WH_B'" + inserts));
        assertEquals("INSERT INTO ran VALUES (2)", one(listing + inserts));
    }

    /**
     * The name a call gives is read as an identifier: a bare one folds to upper case, and one of mixed case or with
     * a space is "double-quoted within the single quotes" (documented). A quoted name in another case is another
     * warehouse or user.
     */
    @Test
    public void aNameIsReadAsAnIdentifier() {
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS history_wh_c");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS \"History Wh\"");
        engine.execute("CREATE TABLE named (a INT)");
        engine.execute("USE WAREHOUSE history_wh_c");
        engine.execute("INSERT INTO named VALUES (1)");
        engine.execute("USE WAREHOUSE \"History Wh\"");
        engine.execute("INSERT INTO named VALUES (2)");
        final String listing = "SELECT LISTAGG(QUERY_TEXT, '; ') FROM "
            + "TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_WAREHOUSE(";
        final String inserts = ")) WHERE QUERY_TEXT LIKE 'INSERT INTO named%'";
        assertEquals("INSERT INTO named VALUES (1)", one(listing + "WAREHOUSE_NAME => 'history_wh_c'" + inserts));
        assertEquals("INSERT INTO named VALUES (1)",
            one(listing + "WAREHOUSE_NAME => '\"HISTORY_WH_C\"'" + inserts));
        assertEquals("", one(listing + "WAREHOUSE_NAME => '\"history_wh_c\"'" + inserts));
        assertEquals("INSERT INTO named VALUES (2)", one(listing + "WAREHOUSE_NAME => '\"History Wh\"'" + inserts));
        assertEquals("", one(listing + "WAREHOUSE_NAME => '\"HISTORY WH\"'" + inserts));

        engine.execute("SELECT 'marker-named-user'");
        final String marked = ") WHERE QUERY_TEXT = 'SELECT ''marker-named-user'''";
        final String byUser = "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_USER(";
        assertEquals("1", one(byUser + "USER_NAME => LOWER(CURRENT_USER()))" + marked));
        assertEquals("1", one(byUser + "USER_NAME => '\"' || CURRENT_USER() || '\"')" + marked));
        assertEquals("0", one(byUser + "USER_NAME => '\"' || LOWER(CURRENT_USER()) || '\"')" + marked));
    }

    /** The end-time range keeps the statements that ended in it; one with no end is left out once the range has one. */
    @Test
    public void theEndTimeRangeBoundsTheListing() {
        engine.execute("SELECT 'marker-range'");
        final String ended = one("SELECT TO_VARCHAR(END_TIME, 'YYYY-MM-DD\"T\"HH24:MI:SS.FF3TZH:TZM') FROM "
            + "TABLE(INFORMATION_SCHEMA.QUERY_HISTORY()) WHERE QUERY_TEXT = 'SELECT ''marker-range'''");
        for (final String function : new String[] {"QUERY_HISTORY", "QUERY_HISTORY_BY_SESSION",
            "QUERY_HISTORY_BY_USER"}) {
            final String listing = "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA." + function + "(";
            final String marked = ")) WHERE QUERY_TEXT = 'SELECT ''marker-range'''";
            final String at = "'" + ended + "'::TIMESTAMP_LTZ";
            assertEquals("1", one(listing + "END_TIME_RANGE_START => " + at + ", END_TIME_RANGE_END => " + at + marked));
            assertEquals("0", one(listing + "END_TIME_RANGE_END => DATEADD('hour', -1, " + at + ")" + marked));
            assertEquals("0", one(listing + "END_TIME_RANGE_START => DATEADD('hour', 1, " + at + ")" + marked));
        }
        assertEquals("0", one("SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY(END_TIME_RANGE_END => "
            + "CURRENT_TIMESTAMP())) WHERE EXECUTION_STATUS = 'RUNNING'"));
        assertEquals("1", one("SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION("
            + "END_TIME_RANGE_START => DATEADD('hour', -1, CURRENT_TIMESTAMP()))) WHERE EXECUTION_STATUS = 'RUNNING'"));
    }

    @Test
    public void aLimitAboveTenThousandIsRefused() {
        for (final String function : new String[] {"QUERY_HISTORY", "QUERY_HISTORY_BY_SESSION", "QUERY_HISTORY_BY_USER",
            "QUERY_HISTORY_BY_WAREHOUSE"}) {
            final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.executeQuery("SELECT * FROM TABLE(INFORMATION_SCHEMA." + function
                        + "(RESULT_LIMIT => 10001))");
                }
            });
            assertTrue(refused.getMessage().contains("Value for parameter RESULT_LIMIT exceeds maximum allowable value "
                + "(10,000)."), refused.getMessage());
        }
    }
}
