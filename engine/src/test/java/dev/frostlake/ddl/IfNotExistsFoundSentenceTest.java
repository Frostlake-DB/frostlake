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

package dev.frostlake.ddl;

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CREATE … IF NOT EXISTS that finds its object answers "<NAME> already exists, statement succeeded.", whatever
 * the kind: a task and a compute pool as a table, a view, a sequence, a stream and a file format do, and never
 * "successfully created" for an object it left alone. The object found stays as it was.
 */
public class IfNotExistsFoundSentenceTest extends BaseDatabaseTest {

    @AfterEach
    public void dropThePoolThisClassCreates() {
        if (!isLiveSnowflake()) {
            engine.execute("DROP COMPUTE POOL IF EXISTS INE_POOL");
        }
    }

    private String status(final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValue(0));
    }

    @Test
    public void aTaskFoundIsReportedAsExisting() {
        assertEquals("Task INE_TASK successfully created.",
            status("CREATE TASK IF NOT EXISTS ine_task SCHEDULE = '60 MINUTE' AS SELECT 1"));
        assertEquals("INE_TASK already exists, statement succeeded.",
            status("CREATE TASK IF NOT EXISTS ine_task SCHEDULE = '30 MINUTE' AS SELECT 2"));
        assertEquals("INE_TASK already exists, statement succeeded.",
            status("CREATE TASK IF NOT EXISTS test_db.test_schema.ine_task AS SELECT 3"));
        assertEquals("SELECT 1", String.valueOf(engine.executeQuery(
            "SHOW TASKS LIKE 'INE_TASK' ->> SELECT \"definition\" FROM $1").getRows().get(0).getValue(0)));
        assertEquals("Task INE_TASK successfully created.",
            status("CREATE OR REPLACE TASK ine_task SCHEDULE = '60 MINUTE' AS SELECT 4"));
        assertEquals("Task ine quoted successfully created.",
            status("CREATE TASK IF NOT EXISTS \"ine quoted\" AS SELECT 1"));
        assertEquals("ine quoted already exists, statement succeeded.",
            status("CREATE TASK IF NOT EXISTS \"ine quoted\" AS SELECT 1"));
    }

    @Test
    public void aComputePoolFoundIsReportedAsExisting() {
        if (isLiveSnowflake()) {
            return;
        }
        final String options = " MIN_NODES = 1 MAX_NODES = 1 INSTANCE_FAMILY = CPU_X64_XS INITIALLY_SUSPENDED = TRUE";
        assertEquals("Compute pool INE_POOL successfully created.",
            status("CREATE COMPUTE POOL IF NOT EXISTS INE_POOL" + options));
        assertEquals("INE_POOL already exists, statement succeeded.",
            status("CREATE COMPUTE POOL IF NOT EXISTS INE_POOL" + options));
    }

    @Test
    public void theOtherKindsAnswerTheSame() {
        final String[][] kinds = {
            {"TABLE", "ine_t", "(a INT)"},
            {"VIEW", "ine_v", "AS SELECT 1 AS a"},
            {"SEQUENCE", "ine_s", ""},
            {"STREAM", "ine_sm", "ON TABLE ine_t"},
            {"FILE FORMAT", "ine_ff", "TYPE = CSV"},
        };
        for (final String[] kind : kinds) {
            final String create = "CREATE " + kind[0] + " IF NOT EXISTS " + kind[1] + " " + kind[2];
            engine.execute(create);
            assertEquals(kind[1].toUpperCase(Locale.ROOT) + " already exists, statement succeeded.",
                status(create), create);
        }
    }
}
