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
package dev.frostlake.scripting;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * On an engine with a write-ahead log, the statements a JavaScript procedure's handler sends are logged each where
 * it ran ({@code concurrency.parallelWrites}), not the CALL: a restart replays them without running the handler,
 * and leaves what the live run left. No checkpoint is taken, so the state after the restart is the log's alone.
 */
public class JavaScriptProcedureLoggedTest {

    private Path dir;
    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("wal_javascript_procedure_test_");
        start();
    }

    @AfterEach
    public void tearDown() throws IOException {
        if (engine != null) {
            engine.shutdown();
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                    throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(final Path left, final IOException failed) throws IOException {
                Files.deleteIfExists(left);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void start() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(config);
        session = engine.createSession();
    }

    private List<String> rows(final String sql) {
        final List<String> rows = new ArrayList<String>();
        for (final Row row : engine.executeQuery(sql, session).getRows()) {
            rows.add(String.valueOf(row.getValues()));
        }
        return rows;
    }

    @Test
    public void theStatementsAHandlerSendsReplayWithoutTheHandler() {
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT, s VARCHAR)", session);
        engine.execute("""
            CREATE PROCEDURE fill(n FLOAT) RETURNS FLOAT LANGUAGE JAVASCRIPT AS $$
                snowflake.execute({sqlText: "CREATE OR REPLACE TEMPORARY TABLE mine (k INT)"});
                for (var i = 0; i < N; i++) {
                    snowflake.execute({sqlText: "INSERT INTO mine VALUES (?)", binds: [i]});
                }
                snowflake.execute({sqlText: "BEGIN"});
                snowflake.execute({sqlText: "INSERT INTO t SELECT k, 'row ' || k FROM mine"});
                snowflake.execute({sqlText: "UPDATE t SET s = s || '!' WHERE k = 1"});
                snowflake.execute({sqlText: "COMMIT"});
                var rs = snowflake.execute({sqlText: "SELECT COUNT(*) FROM t"});
                rs.next();
                snowflake.execute({sqlText: "INSERT INTO t VALUES (100, 'counted " + rs.getColumnValue(1) + "')"});
                snowflake.execute({sqlText: "DROP TABLE mine"});
                return rs.getColumnValue(1);
            $$
            """, session);

        engine.execute("CALL fill(3)", session);
        final List<String> live = rows("SELECT k, s FROM d.PUBLIC.t ORDER BY k");
        assertEquals("[[0, row 0], [1, row 1!], [2, row 2], [100, counted 3]]", live.toString());

        final File[] snapshots = dir.resolve("wal-checkpoints").toFile().listFiles();
        assertTrue(snapshots == null || snapshots.length == 0, "the run took no checkpoint");
        engine.shutdown();
        start();
        assertEquals(0, engine.getEngine().getWalReplayFailures().size(), "every record replays");

        assertEquals(live, rows("SELECT k, s FROM d.PUBLIC.t ORDER BY k"));
    }
}
