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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * TASK_HISTORY's STATE of a failed run that suspended its task is FAILED_AND_AUTO_SUSPENDED, "task failed, and was
 * automatically suspended" (documented): the run that reaches SUSPEND_TASK_AFTER_NUM_FAILURES on a started task. The
 * failures before it are FAILED, as are those of a task that was never resumed, which nothing suspends. Engine only:
 * the tasks are run by EXECUTE TASK and the scheduler is not waited for.
 */
public class TaskHistoryAutoSuspendedTest {

    @TempDir
    Path dir;

    private EngineConfig walConfig() {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return cfg;
    }

    /** The states TASK_HISTORY lists for a task's runs that ran, oldest first. */
    private static String states(final DatabaseEngine engine, final String task, final String more) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery("SELECT STATE FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY(TASK_NAME"
                + " => '" + task + "'" + more + ")) WHERE QUERY_ID IS NOT NULL ORDER BY QUERY_START_TIME, "
                + "COMPLETED_TIME").getRows()) {
            out.append(out.length() > 0 ? "," : "").append(row.getValue(0));
        }
        return out.toString();
    }

    /** The task's state as SHOW TASKS lists it. */
    private static String stateOf(final DatabaseEngine engine, final String task) {
        engine.executeQuery("SHOW TASKS");
        return String.valueOf(engine.executeQuery("SELECT \"state\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) "
            + "WHERE \"name\" = '" + task + "'").getRows().get(0).getValue(0));
    }

    @Test
    public void theFailureThatSuspendsAStartedTaskIsListedAsSuch() {
        DatabaseEngine engine = new DatabaseEngine(walConfig());
        try {
            engine.execute("CREATE DATABASE ts");
            engine.execute("USE SCHEMA ts.public");
            engine.execute("CREATE TASK started SCHEDULE = '60 MINUTE' SUSPEND_TASK_AFTER_NUM_FAILURES = 2"
                + " AS INSERT INTO ts.public.no_such_table VALUES (1)");
            engine.execute("CREATE TASK never_resumed SCHEDULE = '60 MINUTE' SUSPEND_TASK_AFTER_NUM_FAILURES = 2"
                + " AS INSERT INTO ts.public.no_such_table VALUES (1)");
            engine.execute("ALTER TASK started RESUME");
            engine.execute("EXECUTE TASK started");
            assertEquals("FAILED", states(engine, "STARTED", ""));
            assertEquals("started", stateOf(engine, "STARTED"));
            engine.execute("EXECUTE TASK started");
            assertEquals("FAILED,FAILED_AND_AUTO_SUSPENDED", states(engine, "STARTED", ""));
            assertEquals("FAILED,FAILED_AND_AUTO_SUSPENDED", states(engine, "STARTED", ", ERROR_ONLY => TRUE"));
            assertEquals("suspended", stateOf(engine, "STARTED"));
            engine.execute("EXECUTE TASK never_resumed");
            engine.execute("EXECUTE TASK never_resumed");
            assertEquals("FAILED,FAILED", states(engine, "NEVER_RESUMED", ""));
            engine.checkpoint();
        } finally {
            engine.shutdown();
        }
        engine = new DatabaseEngine(walConfig());
        try {
            engine.execute("USE SCHEMA ts.public");
            assertEquals("FAILED,FAILED_AND_AUTO_SUSPENDED", states(engine, "STARTED", ""));
            assertEquals("FAILED,FAILED", states(engine, "NEVER_RESUMED", ""));
        } finally {
            engine.shutdown();
        }
    }
}
