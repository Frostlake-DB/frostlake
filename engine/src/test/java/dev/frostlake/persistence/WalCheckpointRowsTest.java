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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static dev.frostlake.persistence.CheckpointEngine.answer;
import static dev.frostlake.persistence.CheckpointEngine.names;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A checkpoint writes the rows no checkpoint before it wrote, and no others: what a statement writes of a large table
 * is what the next checkpoint does, and a table that is renamed, swapped, cloned, dropped or brought back is not
 * written again. A restart begins with all of them.
 *
 * <p>The files of the checkpoints are looked into, so the class is embedded-only.
 */
public class WalCheckpointRowsTest {

    private static final String SUMS = "SELECT COUNT(*), SUM(i), COUNT(DISTINCT s) FROM ";

    @TempDir
    Path dir;

    private Path data;
    private CheckpointEngine files;
    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() throws IOException {
        data = dir.resolve("data");
        files = new CheckpointEngine(data);
        engine = files.start();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("CREATE TABLE t (i INT, s VARCHAR)");
        engine.execute("INSERT INTO t SELECT SEQ4(), 'row ' || SEQ4() FROM TABLE(GENERATOR(ROWCOUNT => 5000))");
        assertEquals(5000, files.checkpoint(engine));
    }

    @AfterEach
    public void tearDown() {
        files.stopAll();
    }

    private void assertRestarts(final String sql) {
        final String expected = answer(engine, sql);
        engine = files.start();
        assertTrue(engine.getWalReplayFailures().isEmpty(), String.valueOf(engine.getWalReplayFailures()));
        assertEquals(expected, answer(engine, sql.replace("FROM ", "FROM d.PUBLIC.")));
        engine.execute("USE SCHEMA d.PUBLIC");
    }

    @Test
    public void nothingIsWrittenWhereNothingChanged() throws IOException {
        assertEquals(0, files.checkpoint(engine));
        assertEquals(Collections.singletonList("r-1.dat"), names(files.rows()));
        assertEquals(Arrays.asList("cp-2", "rows"), names(files.checkpoints()));
        assertRestarts(SUMS + "t");
        assertEquals(0, files.checkpoint(engine), "a restart knows the rows it read back");
    }

    @Test
    public void aStatementsRowsAreWrittenAlone() throws IOException {
        engine.execute("UPDATE t SET s = 'new' WHERE i = 2500");
        assertEquals(1, files.checkpoint(engine));
        engine.execute("INSERT INTO t SELECT SEQ4() + 5000, 'added' FROM TABLE(GENERATOR(ROWCOUNT => 100))");
        assertEquals(100, files.checkpoint(engine));
        engine.execute("DELETE FROM t WHERE i = 0");
        assertEquals(0, files.checkpoint(engine), "every row behind it has moved, and none has changed");
        engine.execute("UPDATE t SET s = 'tenth' WHERE i % 10 = 5");
        assertEquals(510, files.checkpoint(engine));
        engine.execute("MERGE INTO t USING (SELECT 7 AS i UNION ALL SELECT 9000) n ON t.i = n.i "
            + "WHEN MATCHED THEN UPDATE SET s = 'merged' WHEN NOT MATCHED THEN INSERT VALUES (n.i, 'merged')");
        assertEquals(2, files.checkpoint(engine));
        assertRestarts(SUMS + "t");
        assertEquals("5100", answer(engine, "SELECT COUNT(*) FROM t"));
        assertEquals("merged | merged", answer(engine, "SELECT s FROM t WHERE i IN (7, 9000)"));
        assertEquals(0, files.checkpoint(engine));
    }

    @Test
    public void aTableKeepsItsRowsUnderAnyName() throws IOException {
        engine.execute("ALTER TABLE t RENAME TO u");
        assertEquals(0, files.checkpoint(engine));
        engine.execute("CREATE TABLE t (i INT, s VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 'one')");
        engine.execute("ALTER TABLE t SWAP WITH u");
        assertEquals(1, files.checkpoint(engine));
        assertEquals("1, one", answer(engine, "SELECT * FROM u"));
        engine.execute("CREATE TABLE c CLONE t");
        assertEquals(0, files.checkpoint(engine), "a clone's rows are its source's");
        engine.execute("UPDATE c SET s = 'of the clone' WHERE i = 3");
        assertEquals(1, files.checkpoint(engine));
        engine.execute("DROP TABLE t");
        assertEquals(0, files.checkpoint(engine));
        engine = files.start();
        engine.execute("USE SCHEMA d.PUBLIC");
        assertEquals(0, files.checkpoint(engine));
        engine.execute("UNDROP TABLE t");
        assertEquals(0, files.checkpoint(engine));
        assertEquals("row 3 | of the clone",
            answer(engine, "SELECT s FROM t WHERE i = 3 UNION ALL SELECT s FROM c WHERE i = 3"));
        assertRestarts(SUMS + "t");
        assertRestarts(SUMS + "c");
    }

    @Test
    public void aTableAndItsCloneOfOneIntervalAreWrittenOnce() throws IOException {
        engine.execute("CREATE TABLE n AS SELECT * FROM t WHERE i < 2000");
        engine.execute("CREATE TABLE a CLONE n");
        assertEquals(2000, files.checkpoint(engine));
        assertRestarts(SUMS + "a");
    }

    @Test
    public void aDroppedSchemaIsNotWrittenAgain() throws IOException {
        engine.execute("CREATE SCHEMA e CLONE PUBLIC");
        assertEquals(0, files.checkpoint(engine));
        engine.execute("DROP SCHEMA e");
        assertEquals(0, files.checkpoint(engine));
        engine = files.start();
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("UNDROP SCHEMA e");
        assertEquals("5000", answer(engine, "SELECT COUNT(*) FROM e.t"));
        assertEquals(0, files.checkpoint(engine));
    }

    @Test
    public void aColumnAddedOrDroppedWritesTheTableOnce() throws IOException {
        engine.execute("UPDATE t SET s = 'before' WHERE i < 10");
        assertEquals(10, files.checkpoint(engine));
        engine.execute("ALTER TABLE t ADD COLUMN n INT DEFAULT 5");
        assertEquals(5010, files.checkpoint(engine), "the ten rows of the history take the column too");
        assertEquals(0, files.checkpoint(engine));
        engine.execute("ALTER TABLE t DROP COLUMN s");
        assertEquals(5010, files.checkpoint(engine));
        assertEquals(0, files.checkpoint(engine));
        engine = files.start();
        engine.execute("USE SCHEMA d.PUBLIC");
        assertEquals(0, files.checkpoint(engine));
        assertEquals("5000, 12497500, 25000", answer(engine, "SELECT COUNT(*), SUM(i), SUM(n) FROM t"));
    }

    @Test
    public void thePastReadsTheSameAfterARestart() throws IOException {
        engine.execute("UPDATE t SET s = 'first' WHERE i = 1");
        final String first = answer(engine, "SELECT LAST_QUERY_ID()");
        files.checkpoint(engine);
        engine.execute("DELETE FROM t WHERE i < 1000");
        final String second = answer(engine, "SELECT LAST_QUERY_ID()");
        files.checkpoint(engine);
        engine.execute("TRUNCATE TABLE t");
        files.checkpoint(engine);
        final String past = "SELECT COUNT(*), MIN(i), MAX(CASE WHEN i = 1 THEN s END) "
            + "FROM d.PUBLIC.t BEFORE(STATEMENT => '";
        for (int run = 0; run < 2; run++) {
            assertEquals("5000, 0, row 1", answer(engine, past + first + "')"));
            assertEquals("5000, 0, first", answer(engine, past + second + "')"));
            assertEquals("0", answer(engine, "SELECT COUNT(*) FROM d.PUBLIC.t"));
            engine = files.start();
            assertTrue(engine.getWalReplayFailures().isEmpty(), String.valueOf(engine.getWalReplayFailures()));
        }
    }

    @Test
    public void manyTablesShareAFile() throws IOException {
        for (int i = 0; i < 1000; i++) {
            engine.execute("CREATE TABLE t" + i + " (i INT)");
        }
        engine.execute("INSERT INTO t500 VALUES (500)");
        assertEquals(1, files.checkpoint(engine));
        assertEquals(Arrays.asList("r-1.dat", "r-2.dat"), names(files.rows()));
        assertEquals(Collections.singletonList("state"), names(files.checkpoints().resolve("cp-2")));
        engine = files.start();
        assertEquals("500", answer(engine, "SELECT i FROM d.PUBLIC.t500"));
        assertEquals("1001", answer(engine, "SELECT COUNT(*) FROM d.INFORMATION_SCHEMA.TABLES "
            + "WHERE TABLE_SCHEMA = 'PUBLIC'"));
    }

    @Test
    public void aCopyOfAStoppedDirectoryIsAllABackupNeeds() throws IOException {
        engine.execute("UPDATE t SET s = 'new' WHERE i = 2500");
        files.checkpoint(engine);
        engine.execute("INSERT INTO t VALUES (6000, 'logged')");
        engine.shutdown();
        final Path copy = DirectoryCopies.copy(data, dir.resolve("copy"));
        final CheckpointEngine backup = new CheckpointEngine(copy);
        try {
            assertEquals("5001, 12503500, 5001", answer(backup.start(), SUMS + "d.PUBLIC.t"));
        } finally {
            backup.stopAll();
        }
    }
}
