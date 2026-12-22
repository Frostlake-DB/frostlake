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
package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.functions.StatementAnswers;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * INFORMATION_SCHEMA.CURRENT_TASK_GRAPHS: the graph runs a resumed scheduled root task has coming up. The function
 * tells every graph of the account, an account's own among them, so the test reads its own roots by name.
 */
public class CurrentTaskGraphsFunctionTest extends BaseDatabaseTest {

    private ResultSet coming(final String root) {
        return engine.executeQuery("SELECT * FROM TABLE(INFORMATION_SCHEMA.CURRENT_TASK_GRAPHS(ROOT_TASK_NAME => '"
            + root + "'))");
    }

    @Test
    public void aResumedScheduledRootIsScheduled() {
        engine.execute("CREATE TASK c_hourly SCHEDULE = '60 MINUTE' AS SELECT 1");
        engine.execute("CREATE TASK c_manual AS SELECT 1");
        assertEquals(0, coming("C_HOURLY").getRowCount(), "a suspended task has no graph run coming");
        engine.execute("ALTER TASK c_hourly RESUME");
        try {
            final ResultSet rs = coming("C_HOURLY");
            assertEquals(1, rs.getRowCount());
            assertEquals("C_HOURLY", rs.getRows().get(0).getValue(rs.getColumnIndex("ROOT_TASK_NAME")));
            assertEquals("TEST_DB", rs.getRows().get(0).getValue(rs.getColumnIndex("DATABASE_NAME")));
            assertEquals("SCHEDULED", rs.getRows().get(0).getValue(rs.getColumnIndex("STATE")));
            assertEquals("SCHEDULE", rs.getRows().get(0).getValue(rs.getColumnIndex("SCHEDULED_FROM")));
            assertTrue(rs.getRows().get(0).getValue(rs.getColumnIndex("SCHEDULED_TIME")) != null);
            assertEquals(21, rs.getColumns().size());
            assertEquals("SCHEDULED_FROM", rs.getColumns().get(14).getName(), "after ATTEMPT_NUMBER");
            assertEquals("SCHEDULED_BY_USER", rs.getColumns().get(18).getName());
            assertEquals("GRAPH_ID", rs.getColumns().get(19).getName());
            assertEquals("GRAPH_NAME", rs.getColumns().get(20).getName());
            assertNull(rs.getRows().get(0).getValue(rs.getColumnIndex("GRAPH_ID")), "a graph of tasks names no graph");
            assertNull(rs.getRows().get(0).getValue(rs.getColumnIndex("GRAPH_NAME")));
            assertEquals(1, coming("c_hourly").getRowCount(), "the root's name in any case");
            assertEquals(0, coming("C_MANUAL").getRowCount());
        } finally {
            engine.execute("ALTER TASK c_hourly SUSPEND");
        }
        assertEquals(0, coming("C_HOURLY").getRowCount());
    }

    @Test
    public void theLimitKeepsTheGraphRunsFurthestAhead() {
        for (final String[] task : new String[][] {{"t_one", "1 HOUR"}, {"t_two", "2 HOURS"}, {"t_three", "3 HOURS"}}) {
            engine.execute("CREATE TASK " + task[0] + " SCHEDULE = '" + task[1] + "' AS SELECT 1");
            engine.execute("ALTER TASK " + task[0] + " RESUME");
        }
        try {
            final ResultSet two = engine.executeQuery("SELECT root_task_name FROM "
                + "TABLE(INFORMATION_SCHEMA.CURRENT_TASK_GRAPHS(RESULT_LIMIT => 2))");
            assertEquals(2, two.getRowCount());
            if (!isLiveSnowflake()) {
                assertEquals("T_THREE", two.getRows().get(0).getValue(0));
                assertEquals("T_TWO", two.getRows().get(1).getValue(0));
            }
        } finally {
            for (final String task : new String[] {"t_one", "t_two", "t_three"}) {
                engine.execute("ALTER TASK " + task + " SUSPEND");
            }
        }
    }

    /** RESULT_LIMIT is a number of at most 10,000, and the function lives in INFORMATION_SCHEMA. */
    @Test
    public void aLimitBeyondTheWidestOrOfNoNumberIsRefused() {
        assertEquals(
            "SQL compilation error:\n"
                + "Value for parameter RESULT_LIMIT exceeds maximum allowable value (10,000).",
            StatementAnswers.refusalOf(engine, "SELECT * FROM TABLE(INFORMATION_SCHEMA.CURRENT_TASK_GRAPHS(RESULT_LIMIT => 10001))"));
        assertEquals(
            "SQL compilation error:\n"
                + "invalid type [VARCHAR(1)] for parameter 'RESULT_LIMIT'",
            StatementAnswers.refusalOf(engine, "SELECT * FROM TABLE(INFORMATION_SCHEMA.CURRENT_TASK_GRAPHS(RESULT_LIMIT => 'x'))"));
        assertEquals(
            "SQL compilation error:\n"
                + "Invalid identifier CURRENT_TASK_GRAPHS",
            StatementAnswers.refusalOf(engine, "SELECT * FROM TABLE(CURRENT_TASK_GRAPHS())"));
    }
}
