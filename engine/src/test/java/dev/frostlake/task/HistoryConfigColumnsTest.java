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
 * The CONFIG column of the histories (documented). TASK_HISTORY tells the "configuration that the task execution
 * used", the one EXECUTE TASK … USING CONFIG gave included, and NULL when none is set; ALERT_HISTORY tells the
 * "configuration string stored on the alert at the time of this execution", and NULL when it had none. Both stay with
 * the run across a restart. Engine only: the runs are started by EXECUTE TASK and EXECUTE ALERT.
 */
public class HistoryConfigColumnsTest {

    @TempDir
    Path dir;

    private EngineConfig walConfig() {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return cfg;
    }

    /** The first column of each row, joined by " ;; ". */
    private static String column(final DatabaseEngine engine, final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.append(out.length() > 0 ? " ;; " : "").append(row.getValue(0));
        }
        return out.toString();
    }

    private static String taskConfigs(final DatabaseEngine engine) {
        return column(engine, "SELECT NAME || '=' || NVL(CONFIG, 'NULL') FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY())"
            + " WHERE QUERY_ID IS NOT NULL ORDER BY QUERY_START_TIME, COMPLETED_TIME, NAME");
    }

    private static String alertConfigs(final DatabaseEngine engine) {
        return column(engine, "SELECT NAME || '=' || NVL(CONFIG, 'NULL') FROM TABLE(INFORMATION_SCHEMA.ALERT_HISTORY())"
            + " ORDER BY SCHEDULED_TIME, COMPLETED_TIME");
    }

    @Test
    public void aRunTellsTheConfigurationItUsed() {
        final String tasks = "PLAIN=NULL ;; ROOT={\"env\":\"prod\"} ;; CHILD={\"env\":\"prod\"} ;; "
            + "ROOT={\"env\":\"test\"} ;; CHILD={\"env\":\"test\"}";
        final String alerts = "AL={\"k\":1} ;; AL=NULL ;; AL={\"k\":2}";
        DatabaseEngine engine = new DatabaseEngine(walConfig());
        try {
            engine.execute("CREATE DATABASE hc");
            engine.execute("USE SCHEMA hc.public");
            engine.execute("CREATE TASK plain SCHEDULE = '60 MINUTE' AS SELECT 1");
            engine.execute("CREATE TASK root SCHEDULE = '60 MINUTE' CONFIG = '{\"env\":\"prod\"}' AS SELECT 1");
            engine.execute("CREATE TASK child AFTER root AS SELECT 2");
            engine.execute("ALTER TASK child RESUME");
            engine.execute("EXECUTE TASK plain");
            engine.execute("EXECUTE TASK root");
            engine.execute("EXECUTE TASK root USING CONFIG = '{\"env\":\"test\"}'");
            assertEquals(tasks, taskConfigs(engine));

            engine.execute("CREATE ALERT al WAREHOUSE = COMPUTE_WH SCHEDULE = '60 MINUTE' CONFIG = '{\"k\":1}' "
                + "IF (EXISTS (SELECT 1)) THEN SELECT 1");
            engine.execute("EXECUTE ALERT al");
            engine.execute("ALTER ALERT al UNSET CONFIG");
            engine.execute("EXECUTE ALERT al");
            engine.execute("ALTER ALERT al SET CONFIG = '{\"k\":2}'");
            engine.execute("EXECUTE ALERT al");
            // An evaluation keeps the configuration it ran under, not the one the alert has now.
            assertEquals(alerts, alertConfigs(engine));
            engine.checkpoint();
        } finally {
            engine.shutdown();
        }
        engine = new DatabaseEngine(walConfig());
        try {
            engine.execute("USE SCHEMA hc.public");
            assertEquals(tasks, taskConfigs(engine));
            assertEquals(alerts, alertConfigs(engine));
        } finally {
            engine.shutdown();
        }
    }
}
