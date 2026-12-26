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

package dev.frostlake.task;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Two tasks whose names differ only in case, {@code NC_KID} and {@code "nc_kid"}, are two tasks to a graph: a child
 * or a finalizer of one is none of the other's, and SHOW TASKS names the quoted one with its quotes. SHOW TASKS is not
 * run on the live account, so the engine alone is asked.
 */
public class TaskGraphNameCaseTest extends BaseDatabaseTest {

    private static final String PREFIX = "TEST_DB.TEST_SCHEMA.";

    @Override
    protected void setupTest() {
        assumeFalse(isLiveSnowflake(), "SHOW TASKS is not run on the live account");
        engine.execute("CREATE TASK nc_kid SCHEDULE = '60 MINUTE' AS SELECT 1");
        engine.execute("CREATE TASK \"nc_kid\" SCHEDULE = '60 MINUTE' AS SELECT 2");
    }

    private String refusalOf(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    private String taskCell(final String task, final String column) {
        final ResultSet tasks = engine.executeQuery("SHOW TASKS");
        return cell(tasks, soleRowWhere(tasks, "name", task), column).replaceAll("\\s", "");
    }

    /** The names TASK_DEPENDENTS lists for a task, the task itself first. */
    private String dependents(final String task) {
        final ResultSet rs = engine.executeQuery("SELECT NAME FROM TABLE(INFORMATION_SCHEMA.TASK_DEPENDENTS("
            + "TASK_NAME => '" + task + "', RECURSIVE => TRUE))");
        final StringBuilder names = new StringBuilder();
        while (rs.next()) {
            names.append(names.length() > 0 ? "," : "").append(rs.getValue(0));
        }
        return names.toString();
    }

    @Test
    public void aChildFollowsTheTaskOfItsPredecessorsExactName() {
        engine.execute("CREATE TASK nc_upper AFTER nc_kid AS SELECT 3");
        engine.execute("CREATE TASK nc_lower AFTER \"nc_kid\" AS SELECT 4");
        assertEquals("[\"" + PREFIX + "NC_KID\"]", taskCell("NC_UPPER", "predecessors"));
        assertEquals("[\"" + PREFIX + "\\\"nc_kid\\\"\"]", taskCell("NC_LOWER", "predecessors"));
        assertEquals("NC_KID,NC_UPPER", dependents("test_db.test_schema.nc_kid"));
        assertEquals("nc_kid,NC_LOWER", dependents("test_db.test_schema.\"nc_kid\""));
    }

    @Test
    public void aTaskFollowsBothAndLeavesOneOfThem() {
        engine.execute("CREATE TASK nc_both AFTER nc_kid AS SELECT 3");
        engine.execute("ALTER TASK nc_both ADD AFTER \"nc_kid\"");
        assertEquals("[\"" + PREFIX + "NC_KID\",\"" + PREFIX + "\\\"nc_kid\\\"\"]",
            taskCell("NC_BOTH", "predecessors"));
        engine.execute("ALTER TASK nc_both REMOVE AFTER nc_kid");
        assertEquals("[\"" + PREFIX + "\\\"nc_kid\\\"\"]", taskCell("NC_BOTH", "predecessors"));
        assertEquals("Task NC_BOTH does not have predecessor NC_KID.",
            refusalOf("ALTER TASK nc_both REMOVE AFTER nc_kid"));
        assertEquals("nc_kid,NC_BOTH", dependents("test_db.test_schema.\"nc_kid\""));
        assertEquals("NC_KID", dependents("test_db.test_schema.nc_kid"));
    }

    @Test
    public void aFinalizerOfOneIsNoneOfTheOthers() {
        engine.execute("CREATE TASK nc_fin FINALIZE = \"nc_kid\" AS SELECT 5");
        assertEquals("nc_kid,NC_FIN", dependents("test_db.test_schema.\"nc_kid\""));
        assertEquals("NC_KID", dependents("test_db.test_schema.nc_kid"));
        // The other task takes a finalizer of its own and may become a child: it has none yet.
        engine.execute("CREATE TASK nc_fin2 FINALIZE = nc_kid AS SELECT 6");
        engine.execute("DROP TASK nc_fin2");
        engine.execute("CREATE TASK nc_root SCHEDULE = '60 MINUTE' AS SELECT 7");
        engine.execute("ALTER TASK nc_kid UNSET SCHEDULE");
        engine.execute("ALTER TASK nc_kid ADD AFTER nc_root");
        engine.execute("ALTER TASK \"nc_kid\" UNSET SCHEDULE");
        assertEquals("This task has a finalizer and cannot be made a child task. Please remove the finalizer before "
            + "adding a predecessor.", refusalOf("ALTER TASK \"nc_kid\" ADD AFTER nc_root"));
        // Dropping the other task leaves the finalizer where it is.
        engine.execute("DROP TASK nc_kid");
        assertEquals("nc_kid,NC_FIN", dependents("test_db.test_schema.\"nc_kid\""));
    }

    /** A root's graph lists both tasks, each under its own predecessors; a quoted predecessor keeps its quotes. */
    @Test
    public void aGraphListsBothTasksUnderTheirOwnPredecessors() {
        engine.execute("CREATE TASK root SCHEDULE = '60 MINUTE' AS SELECT 1");
        engine.execute("CREATE TASK \"kid\" AFTER root AS SELECT 1");
        engine.execute("CREATE TASK KID AFTER root AS SELECT 1");
        engine.execute("CREATE TASK gc AFTER \"kid\" AS SELECT 1");
        final ResultSet rs = engine.executeQuery("SELECT NAME, PREDECESSORS FROM TABLE(INFORMATION_SCHEMA."
            + "TASK_DEPENDENTS(TASK_NAME => 'TEST_DB.TEST_SCHEMA.ROOT', RECURSIVE => TRUE)) ORDER BY 1");
        final StringBuilder rows = new StringBuilder();
        while (rs.next()) {
            rows.append('[').append(rs.getValue(0)).append(',')
                .append(String.valueOf(rs.getValue(1)).replaceAll("\\s", "")).append(']');
        }
        assertEquals("[GC,[\"" + PREFIX + "\\\"kid\\\"\"]][KID,[\"" + PREFIX + "ROOT\"]][ROOT,[]][kid,[\""
            + PREFIX + "ROOT\"]]", rows.toString());
    }
}
