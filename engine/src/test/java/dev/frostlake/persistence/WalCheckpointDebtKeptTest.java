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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A checkpoint the engine owes stays owed until one is written. A statement that failed after statements of its own
 * had committed owes one, since the log holds no record of it: a checkpoint that cannot be written then is written
 * after the next statement that can, and one owed inside a transaction is written once the transaction has ended,
 * rolled back as well as committed.
 *
 * <p>Engine internals - the checkpoints are counted in the log's directory - so the class is embedded-only.
 */
public class WalCheckpointDebtKeptTest {

    private static final String FAILED = "REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 41 : "
        + "Division by zero";

    @TempDir
    Path dir;

    /** The engines a test leaves running as a process that ended would, shut down once the test is over. */
    private final List<DatabaseEngine> crashed = new ArrayList<DatabaseEngine>();

    @AfterEach
    public void tearDown() {
        for (final DatabaseEngine engine : crashed) {
            engine.shutdown();
        }
    }

    private EngineConfig walConfig() {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return cfg;
    }

    /** An engine the test leaves running when it restarts, with a procedure that writes a row and then fails. */
    private DatabaseEngine crashingEngine() {
        final DatabaseEngine engine = new DatabaseEngine(walConfig());
        crashed.add(engine);
        engine.execute("CREATE DATABASE d");
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("CREATE TABLE runs (n VARCHAR)");
        engine.execute("CREATE PROCEDURE writes_and_fails() RETURNS INT LANGUAGE SQL AS $$ BEGIN "
            + "INSERT INTO runs VALUES ('proc'); SELECT 1/0; RETURN 1; END $$");
        return engine;
    }

    private static String answer(final DatabaseEngine engine, final String sql) {
        try {
            final StringBuilder rows = new StringBuilder();
            for (final Row row : engine.executeQuery(sql).getRows()) {
                rows.append(rows.length() > 0 ? " | " : "").append(row.getValue(0));
            }
            return rows.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** How many checkpoints the log's directory holds. */
    private int checkpoints() {
        int count = 0;
        final File[] made = dir.resolve("wal-checkpoints").toFile().listFiles();
        if (made != null) {
            for (final File checkpoint : made) {
                if (checkpoint.getName().startsWith("cp-") && new File(checkpoint, "catalog.dat").isFile()) {
                    count++;
                }
            }
        }
        return count;
    }

    private String recovered() {
        final DatabaseEngine engine = new DatabaseEngine(walConfig());
        try {
            assertTrue(engine.getWalReplayFailures().isEmpty(), String.valueOf(engine.getWalReplayFailures()));
            return answer(engine, "SELECT n FROM d.PUBLIC.runs ORDER BY n");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void aCheckpointThatCouldNotBeWrittenIsWrittenAfterTheNextStatement() throws IOException {
        final DatabaseEngine engine = crashingEngine();
        // A file stands where the engine's first checkpoint goes, so it cannot be written.
        final Path inTheWay = Files.createDirectories(dir.resolve("wal-checkpoints")).resolve("cp-1");
        Files.write(inTheWay, new byte[] {1});
        assertEquals(FAILED, answer(engine, "CALL writes_and_fails()"));
        assertEquals(0, checkpoints());
        Files.delete(inTheWay);
        assertEquals("proc", answer(engine, "SELECT n FROM runs"));
        assertEquals(1, checkpoints());
        // The process ends here.
        assertEquals("proc", recovered());
    }

    @Test
    public void aCheckpointOwedInsideATransactionIsWrittenOnceItRollsBack() {
        final DatabaseEngine engine = crashingEngine();
        engine.execute("BEGIN");
        assertEquals(FAILED, answer(engine, "CALL writes_and_fails()"));
        assertEquals(0, checkpoints());
        engine.execute("ROLLBACK");
        assertEquals(1, checkpoints());
        assertEquals("", recovered());
    }
}
