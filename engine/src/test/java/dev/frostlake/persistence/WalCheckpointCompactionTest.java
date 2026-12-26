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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static dev.frostlake.persistence.CheckpointEngine.answer;
import static dev.frostlake.persistence.CheckpointEngine.names;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The files of rows do not grow with the number of checkpoints: rows nothing names any more are let go, and files are
 * written into one where there are many. What still reads a row - the table, a point of its past, a dropped table that
 * waits for its UNDROP, a stream - finds it wherever it went.
 *
 * <p>The files of the checkpoints are looked into, so the class is embedded-only.
 */
public class WalCheckpointCompactionTest {

    @TempDir
    Path dir;

    private CheckpointEngine files;

    @AfterEach
    public void tearDown() {
        files.stopAll();
    }

    @Test
    public void hundredsOfCheckpointsTakeNoMoreThanTheRowsDo() throws IOException {
        files = new CheckpointEngine(dir);
        DatabaseEngine engine = files.start();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("CREATE TABLE gone (i INT, s VARCHAR)");
        engine.execute("INSERT INTO gone SELECT SEQ4(), REPEAT('g', 50) || SEQ4() "
            + "FROM TABLE(GENERATOR(ROWCOUNT => 2000))");
        engine.execute("DROP TABLE gone");
        engine.execute("CREATE TABLE t (i INT, n INT, s VARCHAR)");
        engine.execute("INSERT INTO t SELECT SEQ4(), 0, REPEAT('t', 50) || SEQ4() "
            + "FROM TABLE(GENERATOR(ROWCOUNT => 4000))");
        engine.execute("CREATE STREAM changes ON TABLE t");
        engine.execute("CREATE TABLE copied CLONE t");
        assertEquals(6000, files.checkpoint(engine));
        final long once = files.rowBytes();
        String point = null;
        long most = 0L;
        for (int i = 0; i < 300; i++) {
            if (i == 200) {
                point = answer(engine, "SELECT LAST_QUERY_ID()");
            }
            engine.execute(i % 3 == 0 ? "UPDATE t SET n = n + 1 WHERE i % 7 = " + i % 7
                : i % 3 == 1 ? "INSERT INTO t SELECT 4000 + SEQ4(), 0, 'added' FROM TABLE(GENERATOR(ROWCOUNT => 50))"
                : "DELETE FROM t WHERE i >= 4000");
            files.checkpoint(engine);
            most = Math.max(most, files.rowBytes());
            assertTrue(names(files.rows()).size() <= 40, String.valueOf(names(files.rows())));
        }
        assertTrue(point != null);
        final String now = "SELECT COUNT(*), SUM(i), SUM(n) FROM d.PUBLIC.t";
        final String then = now + " AT(STATEMENT => '" + point + "')";
        final String changed = "SELECT COUNT(*), SUM(n), COUNT_IF(METADATA$ACTION = 'DELETE') FROM d.PUBLIC.changes";
        final String[] asked = {now, then, changed, now.replace(".t", ".copied")};
        final String[] told = new String[asked.length];
        for (int i = 0; i < asked.length; i++) {
            told[i] = answer(engine, asked[i]);
        }
        assertEquals("4000, 7998000, 0", told[3]);
        // The history keeps every version of its window, some 600 rows of each third statement.
        assertTrue(most < 25 * once, most + " bytes at most, " + once + " at first");
        engine = files.start();
        assertTrue(engine.getWalReplayFailures().isEmpty(), String.valueOf(engine.getWalReplayFailures()));
        for (int i = 0; i < asked.length; i++) {
            assertEquals(told[i], answer(engine, asked[i]));
        }
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("UNDROP TABLE gone");
        assertEquals("2000, 1999000, 2000", answer(engine, "SELECT COUNT(*), SUM(i), COUNT(DISTINCT s) FROM gone"));
    }

    @Test
    public void withoutAPastTheRowsTakeAtMostAboutTwiceTheirBytes() throws IOException {
        files = new CheckpointEngine(dir);
        final DatabaseEngine engine = files.start(EngineConfig.PROP_TIME_TRAVEL_ENABLED, "false");
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT, n INT, s VARCHAR)");
        engine.execute("INSERT INTO d.PUBLIC.t SELECT SEQ4(), 0, REPEAT('t', 50) || SEQ4() "
            + "FROM TABLE(GENERATOR(ROWCOUNT => 10000))");
        files.checkpoint(engine);
        final long once = files.rowBytes();
        for (int i = 0; i < 200; i++) {
            engine.execute("UPDATE d.PUBLIC.t SET n = n + 1 WHERE i % 5 = " + i % 5);
            files.checkpoint(engine);
            assertTrue(files.rowBytes() < 3 * once, "after " + i + ": " + files.rowBytes() + ", first " + once);
        }
        final DatabaseEngine again = files.start();
        assertEquals("10000, 400000", answer(again, "SELECT COUNT(*), SUM(n) FROM d.PUBLIC.t"));
    }

    @Test
    public void afterAFailedCheckpointOnlyWhatIsNewIsWritten() throws IOException {
        files = new CheckpointEngine(dir);
        final DatabaseEngine engine = files.start(EngineConfig.PROP_TIME_TRAVEL_ENABLED, "false");
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT, n INT, s VARCHAR)");
        engine.execute("INSERT INTO d.PUBLIC.t SELECT SEQ4(), 0, REPEAT('t', 50) || SEQ4() "
            + "FROM TABLE(GENERATOR(ROWCOUNT => 10000))");
        assertEquals(10000, files.checkpoint(engine));
        engine.execute("UPDATE d.PUBLIC.t SET n = 1 WHERE i < 7000");
        assertEquals(7000, files.checkpoint(engine));
        // The first file is due to be written again now, 3,000 rows of it.
        final Path inTheWay = Files.createDirectories(files.checkpoints().resolve("cp-3").resolve("state.tmp"));
        engine.checkpoint();
        Files.delete(inTheWay);
        engine.execute("UPDATE d.PUBLIC.t SET n = 2 WHERE i = 9000");
        assertEquals(1, files.checkpoint(engine), "a disk with little room has it for this");
        assertEquals(2999, files.checkpoint(engine));
        final DatabaseEngine again = files.start();
        assertEquals("10000, 7002", answer(again, "SELECT COUNT(*), SUM(n) FROM d.PUBLIC.t"));
    }
}
