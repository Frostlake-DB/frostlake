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
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TaskHistoryFunctionTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE DATABASE IF NOT EXISTS test_db");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS test_wh");
        engine.execute(
            "CREATE OR REPLACE TASK my_task " +
            "WAREHOUSE = test_wh " +
            "SCHEDULE = '5 MINUTE' " +
            "AS SELECT 1"
        );
    }

    private List<String> runs(final String columns, final String arguments) {
        final ResultSet rs = engine.executeQuery("SELECT " + columns + " FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY("
            + arguments + "))");
        final List<String> runs = new ArrayList<>();
        for (final Row row : rs.getRows()) {
            runs.add(String.valueOf(row.getValues()));
        }
        return runs;
    }

    @Test
    public void aTaskThatNeverRanHasNoRow() {
        assertEquals(Collections.<String>emptyList(), runs("name", "TASK_NAME => 'my_task'"));
        engine.execute("ALTER TASK my_task RESUME");
        try {
            assertEquals(Arrays.asList("[MY_TASK, SCHEDULED, SCHEDULE]"),
                runs("name, state, scheduled_from", "TASK_NAME => 'my_task'"));
        } finally {
            engine.execute("ALTER TASK my_task SUSPEND");
        }
    }

    /** Four runs, one of them failed: newest first, and each argument narrows them. */
    @Test
    public void theArgumentsNarrowTheRuns() {
        Assumptions.assumeFalse(isLiveSnowflake(), "an account runs a task later than the statement that starts it");
        engine.execute("CREATE TABLE step (n INT)");
        engine.execute("CREATE TASK steps WAREHOUSE = test_wh SCHEDULE = '60 MINUTE' AS "
            + "SELECT SYSTEM$SET_RETURN_VALUE('run ' || (6 / (3 - (SELECT MAX(n) FROM step))))");
        for (int n = 1; n <= 4; n++) {
            engine.execute("INSERT INTO step VALUES (" + n + ")");
            engine.execute("EXECUTE TASK steps");
        }
        final String named = "TASK_NAME => 'steps'";
        final List<String> states = runs("state", named);
        assertEquals(Arrays.asList("[SUCCEEDED]", "[FAILED]", "[SUCCEEDED]", "[SUCCEEDED]"), states);
        final List<String> times = new ArrayList<>();
        final String format = "TO_VARCHAR(scheduled_time, 'YYYY-MM-DD\"T\"HH24:MI:SS.FF3TZH:TZM')";
        for (final String time : runs(format, named)) {
            times.add("'" + time.substring(1, time.length() - 1) + "'::TIMESTAMP_LTZ");
        }
        assertEquals(Arrays.asList("[SUCCEEDED]", "[FAILED]"), runs("state", named + ", RESULT_LIMIT => 2"));
        assertEquals(Arrays.asList("[FAILED]"), runs("state", named + ", ERROR_ONLY => TRUE"));
        assertEquals(states, runs("state", named + ", ERROR_ONLY => FALSE"));
        assertEquals(Arrays.asList("[SUCCEEDED]", "[FAILED]"),
            runs("state", named + ", SCHEDULED_TIME_RANGE_START => " + times.get(1)));
        assertEquals(Arrays.asList("[SUCCEEDED]", "[SUCCEEDED]"),
            runs("state", named + ", SCHEDULED_TIME_RANGE_END => " + times.get(2)));
        assertEquals(Arrays.asList("[FAILED]", "[SUCCEEDED]"), runs("state", named + ", SCHEDULED_TIME_RANGE_START => "
            + times.get(2) + ", SCHEDULED_TIME_RANGE_END => " + times.get(1)));
        assertEquals(Collections.<String>emptyList(),
            runs("state", named + ", SCHEDULED_TIME_RANGE_END => DATEADD('hour', -1, CURRENT_TIMESTAMP())"));
        final List<String> values = runs("return_value", named);
        assertEquals(4, values.size());
        assertEquals("[null]", values.get(1), "a failed run returned nothing, not the value of the run before it");
        assertTrue(values.get(3).startsWith("[run 3"), values.get(3));
        assertTrue(values.get(0).startsWith("[run -6"), values.get(0));
    }

    @Test
    public void theRootTasksIdKeepsItsGraph() {
        Assumptions.assumeFalse(isLiveSnowflake(), "an account runs a task later than the statement that starts it");
        engine.execute("CREATE TASK kid WAREHOUSE = test_wh AFTER my_task AS SELECT 2");
        engine.execute("CREATE TASK other WAREHOUSE = test_wh SCHEDULE = '60 MINUTE' AS SELECT 3");
        engine.execute("ALTER TASK kid RESUME");
        engine.execute("EXECUTE TASK my_task");
        engine.execute("EXECUTE TASK other");
        final ResultSet shown = engine.executeQuery("SHOW TASKS LIKE 'MY_TASK'");
        final String id = String.valueOf(shown.getRows().get(0).getValue(shown.getColumnIndex("id")));
        final List<String> names = runs("name", "ROOT_TASK_ID => '" + id + "'");
        Collections.sort(names);
        assertEquals(Arrays.asList("[KID]", "[MY_TASK]"), names);
    }

    /**
     * TASK_HISTORY lives ONLY under INFORMATION_SCHEMA — the bare name resolves to nothing. This test
     * asserted the opposite, which is a spelling no account runs; the database-qualified form is the
     * other one that works.
     */
    @Test
    public void theBareNameIsNotAFunction() {
        final RuntimeException thrown = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT * FROM TABLE(TASK_HISTORY())");
            }
        });
        Throwable root = thrown;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertEquals("SQL compilation error:\nInvalid identifier TASK_HISTORY", root.getMessage());

        final ResultSet qualified = engine.executeQuery(
            "SELECT * FROM TABLE(test_db.INFORMATION_SCHEMA.TASK_HISTORY(RESULT_LIMIT => 1))");
        assertNotNull(qualified);
    }

    /** A task name given as NULL is a name not given: the runs of every task are told, as with no argument. */
    @Test
    public void aNullTaskNameIsANameNotGiven() {
        engine.execute("ALTER TASK my_task RESUME");
        try {
            final String mine = "name, state, scheduled_from";
            assertEquals(runs(mine, ""), runs(mine, "TASK_NAME => NULL"));
            assertTrue(runs(mine, "TASK_NAME => NULL").contains("[MY_TASK, SCHEDULED, SCHEDULE]"),
                String.valueOf(runs(mine, "TASK_NAME => NULL")));
            assertEquals(runs(mine, ""), runs(mine, "TASK_NAME => NULL, RESULT_LIMIT => NULL, ERROR_ONLY => NULL"));
        } finally {
            engine.execute("ALTER TASK my_task SUSPEND");
        }
    }
}
