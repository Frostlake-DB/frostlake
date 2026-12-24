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

package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A parameter set by the reserved word it documents, or a routine's level set by a word, is there again after a
 * restart on the write-ahead log: the log holds each statement as it was written, and the replay reads the word as
 * the statement's first run did.
 */
public class ParameterWordWalReplayTest {

    private Path dir;

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("wal_parameter_words_");
        Files.createDirectories(dir.resolve("stages"));
    }

    @AfterEach
    public void tearDown() {
        deleteRecursively(dir.toFile());
    }

    private static void deleteRecursively(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    private EngineConfig walConfig() {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        cfg.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, dir.resolve("stages").toString());
        return cfg;
    }

    /** The one row a parameter listing answers: its key, value and level. */
    private static String parameter(final DatabaseEngine engine, final String sql) {
        final Row row = engine.executeQuery(sql).getRows().get(0);
        return row.getValue(0) + "|" + row.getValue(1) + "|" + row.getValue(3);
    }

    @Test
    public void theWordsAreReadAgainWhenTheLogReplays() {
        final DatabaseEngine first = new DatabaseEngine(walConfig());
        first.execute("ALTER ACCOUNT SET METRIC_LEVEL = ALL");
        first.execute("ALTER ACCOUNT SET SQL_TRACE_QUERY_TEXT = ON");
        first.execute("CREATE DATABASE wr_db METRIC_LEVEL = ALL");
        first.execute("CREATE SCHEMA wr_db.wr_s METRIC_LEVEL = NONE");
        first.execute("ALTER SCHEMA wr_db.wr_s SET METRIC_LEVEL = ALL");
        first.execute("USE SCHEMA wr_db.wr_s");
        first.execute("CREATE FUNCTION wr_f(x FLOAT) RETURNS FLOAT AS 'x'");
        first.execute("ALTER FUNCTION wr_f(FLOAT) SET LOG_LEVEL = WARN, METRIC_LEVEL = ALL");
        first.execute("CREATE TASK wr_t SCHEDULE = '60 MINUTE' METRIC_LEVEL = ALL AS SELECT 1");
        first.execute("CREATE USER wr_u METRIC_LEVEL = ALL");
        first.shutdown();

        final DatabaseEngine recovered = new DatabaseEngine(walConfig());
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            recovered.execute("USE SCHEMA wr_db.wr_s");
            assertEquals("METRIC_LEVEL|ALL|ACCOUNT",
                parameter(recovered, "SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN ACCOUNT"));
            assertEquals("SQL_TRACE_QUERY_TEXT|ON|ACCOUNT",
                parameter(recovered, "SHOW PARAMETERS LIKE 'SQL_TRACE_QUERY_TEXT' IN ACCOUNT"));
            assertEquals("METRIC_LEVEL|ALL|DATABASE",
                parameter(recovered, "SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN DATABASE wr_db"));
            assertEquals("METRIC_LEVEL|ALL|SCHEMA",
                parameter(recovered, "SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN SCHEMA wr_db.wr_s"));
            assertEquals("LOG_LEVEL|WARN|FUNCTION",
                parameter(recovered, "SHOW PARAMETERS LIKE 'LOG_LEVEL' IN FUNCTION wr_f(FLOAT)"));
            assertEquals("METRIC_LEVEL|ALL|FUNCTION",
                parameter(recovered, "SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN FUNCTION wr_f(FLOAT)"));
            assertEquals("METRIC_LEVEL|ALL|TASK",
                parameter(recovered, "SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN TASK wr_t"));
            assertEquals("METRIC_LEVEL|ALL|USER",
                parameter(recovered, "SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN USER wr_u"));
        } finally {
            recovered.shutdown();
        }
    }
}
