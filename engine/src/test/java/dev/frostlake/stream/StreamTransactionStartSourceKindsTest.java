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

package dev.frostlake.stream;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A transaction reads a stream on a stage or on a dynamic table as of its BEGIN, as it reads one on a table: what a
 * refresh another session runs after the BEGIN registers is not among its reads, and is there for the read after its
 * commit. Each case runs where a session's statements take turns and where they write in parallel.
 */
public class StreamTransactionStartSourceKindsTest {

    @TempDir
    Path files;

    private ConcurrentDatabaseEngine engine;
    private SessionContext sessionA;
    private SessionContext sessionB;

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        sessionA = engine.createSession();
        sessionB = engine.createSession();
        engine.execute("CREATE DATABASE sk", sessionA);
        engine.execute("USE SCHEMA sk.PUBLIC", sessionA);
        engine.execute("USE SCHEMA sk.PUBLIC", sessionB);
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.execute("DROP DATABASE IF EXISTS sk", sessionB);
            engine.shutdown();
        }
    }

    private String rows(final SessionContext session, final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql, session).getRows()) {
            out.append(out.length() == 0 ? "" : " ;; ").append(row.getValues());
        }
        return out.toString();
    }

    private void stage(final String name) throws IOException {
        final Path file = files.resolve(name);
        Files.writeString(file, "1,a\n");
        engine.execute("PUT file://" + file.toAbsolutePath() + " @st AUTO_COMPRESS=FALSE", sessionB);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStageRefreshAfterTheBeginWaitsForTheNextRead(final boolean parallelWrites) throws IOException {
        start(parallelWrites);
        engine.execute("CREATE STAGE st DIRECTORY = (ENABLE = TRUE)", sessionA);
        engine.execute("CREATE STREAM ss ON STAGE st", sessionA);
        stage("before.csv");
        engine.execute("ALTER STAGE st REFRESH", sessionB);
        stage("after.csv");
        final String read = "SELECT relative_path, METADATA$ACTION FROM ss ORDER BY 1";
        engine.execute("BEGIN", sessionA);
        engine.execute("ALTER STAGE st REFRESH", sessionB);
        assertEquals("[before.csv, INSERT]", rows(sessionA, read));
        assertEquals("[after.csv, INSERT] ;; [before.csv, INSERT]", rows(sessionB, read));
        engine.execute("COMMIT", sessionA);
        assertEquals("[after.csv, INSERT] ;; [before.csv, INSERT]", rows(sessionA, read));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aDynamicTableRefreshAfterTheBeginWaitsForTheNextRead(final boolean parallelWrites) {
        start(parallelWrites);
        engine.execute("CREATE TABLE t (id INT)", sessionA);
        engine.execute("INSERT INTO t VALUES (1)", sessionA);
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = DOWNSTREAM WAREHOUSE = COMPUTE_WH AS SELECT id FROM t",
            sessionA);
        engine.execute("CREATE STREAM sd ON DYNAMIC TABLE dt", sessionA);
        engine.execute("INSERT INTO t VALUES (2)", sessionA);
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH", sessionB);
        engine.execute("INSERT INTO t VALUES (3)", sessionA);
        final String read = "SELECT id, METADATA$ACTION FROM sd ORDER BY 1";
        engine.execute("BEGIN", sessionA);
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH", sessionB);
        assertEquals("[2, INSERT]", rows(sessionA, read));
        assertEquals("[2, INSERT] ;; [3, INSERT]", rows(sessionB, read));
        engine.execute("COMMIT", sessionA);
        assertEquals("[2, INSERT] ;; [3, INSERT]", rows(sessionA, read));
    }
}
