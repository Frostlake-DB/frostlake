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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * On an engine with a write-ahead log, a block or a procedure that runs its statements beside other sessions'
 * requests ({@code concurrency.parallelWrites}) is logged statement by statement, each where it ran and with the
 * values the body had computed written into it, so a restart replays what the live run left: also where another
 * session committed between two of its statements, and where the body failed part-way. No checkpoint is taken in
 * these tests, so the state after the restart is the log's alone.
 */
public class WalProcedureStatementsTest {

    private Path dir;
    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("wal_procedure_statements_test_");
        start();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT, c INT)", session);
        engine.execute("CREATE TABLE u (k INT)", session);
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

    /** The rows of a query, each as text, in the order asked for. */
    private List<String> rows(final String sql) {
        final ResultSet answer = engine.executeQuery(sql, session);
        final List<String> rows = new ArrayList<String>();
        for (final Row row : answer.getRows()) {
            rows.add(String.valueOf(row.getValues()));
        }
        return rows;
    }

    private String ownerOfMade() {
        return engine.getEngine().getCatalog().getDatabase("D").getSchema("PUBLIC").getTable("MADE_BY_OWNER")
            .getOwner();
    }

    /** Restarts the engine from its log, which must hold everything: no checkpoint was taken. */
    private void restart() {
        final File[] snapshots = dir.resolve("wal-checkpoints").toFile().listFiles();
        assertTrue(snapshots == null || snapshots.length == 0, "the run took no checkpoint");
        engine.shutdown();
        start();
        assertEquals(0, engine.getEngine().getWalReplayFailures().size(), "every record replays");
    }

    @Test
    public void aCommitBetweenTwoStatementsOfAProcedureReplaysBetweenThem() throws InterruptedException {
        engine.execute("CREATE TABLE signal (k INT)", session);
        engine.execute("""
            CREATE PROCEDURE counted() RETURNS INT LANGUAGE SQL AS
            $$
            DECLARE
                waited INT DEFAULT 0;
                seen INT DEFAULT 0;
            BEGIN
                INSERT INTO t SELECT 1, COUNT(*) FROM u;
                INSERT INTO signal VALUES (1);
                WHILE (seen < 2 AND waited < 100000) DO
                    SELECT COUNT(*) INTO :seen FROM signal;
                    waited := waited + 1;
                END WHILE;
                INSERT INTO t SELECT 2, COUNT(*) FROM u;
                RETURN waited;
            END
            $$
            """, session);
        final SessionContext other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
        final AtomicReference<String> missed = new AtomicReference<String>();
        final Thread beside = new Thread(new Runnable() {
            @Override
            public void run() {
                // Once the procedure has stored its first row, another session commits and lets it go on.
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (((Number) engine.executeQuery("SELECT COUNT(*) FROM signal", other).getRows().get(0)
                        .getValues().get(0)).longValue() < 1) {
                    if (System.nanoTime() > deadline) {
                        missed.set("the procedure never stored its first row");
                        return;
                    }
                    Thread.yield();
                }
                engine.execute("INSERT INTO u VALUES (7)", other);
                engine.execute("INSERT INTO signal VALUES (2)", other);
            }
        });
        beside.setDaemon(true);
        beside.start();
        engine.execute("CALL counted()", session);
        beside.join(TimeUnit.SECONDS.toMillis(60));
        assertFalse(beside.isAlive(), "the other session never committed");
        assertNull(missed.get(), missed.get());
        final List<String> live = rows("SELECT k, c FROM d.PUBLIC.t ORDER BY k");
        assertEquals("[[1, 0], [2, 1]]", live.toString(), "the second statement read the other session's commit");

        restart();

        assertEquals(live, rows("SELECT k, c FROM d.PUBLIC.t ORDER BY k"));
    }

    @Test
    public void theValuesABodyComputedGoWithItsStatements() {
        engine.execute("CREATE TABLE kept (n INT, s VARCHAR, ts TIMESTAMP_NTZ, v VARIANT, b BOOLEAN, x FLOAT)", session);
        engine.execute("INSERT INTO u VALUES (1), (2), (3)", session);
        engine.execute("""
            CREATE PROCEDURE keep() RETURNS INT LANGUAGE SQL AS
            $$
            DECLARE
                n INT;
                s VARCHAR DEFAULT 'it''s "quoted" \\ and :colon';
                ts TIMESTAMP_NTZ DEFAULT '2024-02-29 12:34:56.789'::TIMESTAMP_NTZ;
                nothing VARCHAR;
                x FLOAT DEFAULT 1.5e-3;
                c CURSOR FOR SELECT k FROM u ORDER BY k;
            BEGIN
                SELECT COUNT(*) INTO :n FROM u;
                INSERT INTO kept (n, s, ts, b, x) VALUES (:n, :s, :ts, :n > 2, :x);
                INSERT INTO kept (n, s) VALUES (:n + 1, :nothing);
                FOR r IN c DO
                    LET k INT := r.k;
                    INSERT INTO t VALUES (:k, :n * :k);
                END FOR;
                EXECUTE IMMEDIATE 'INSERT INTO t VALUES (?, ?)' USING (n, n);
                EXECUTE IMMEDIATE 'INSERT INTO kept (n, v) SELECT ' || :n || ' + 10, OBJECT_CONSTRUCT(''a'', ' || :n || ')';
                RETURN n;
            END
            $$
            """, session);

        engine.execute("CALL keep()", session);
        final List<String> kept = rows("SELECT n, s, ts, v, b, x FROM d.PUBLIC.kept ORDER BY n");
        final List<String> stored = rows("SELECT k, c FROM d.PUBLIC.t ORDER BY k, c");
        assertEquals(3, kept.size());
        assertEquals("[[1, 3], [2, 6], [3, 3], [3, 9]]", stored.toString());

        restart();

        assertEquals(kept, rows("SELECT n, s, ts, v, b, x FROM d.PUBLIC.kept ORDER BY n"));
        assertEquals(stored, rows("SELECT k, c FROM d.PUBLIC.t ORDER BY k, c"));
    }

    @Test
    public void whatABodyCommittedBeforeItFailedIsInTheLog() {
        engine.execute("""
            CREATE PROCEDURE half() RETURNS INT LANGUAGE SQL AS
            $$
            BEGIN
                INSERT INTO t VALUES (1, 1);
                CREATE TABLE made (k INT);
                INSERT INTO made VALUES (5);
                INSERT INTO nowhere VALUES (1);
                INSERT INTO t VALUES (2, 2);
                RETURN 1;
            END
            $$
            """, session);

        assertThrows(RuntimeException.class, new org.junit.jupiter.api.function.Executable() {
            @Override
            public void execute() {
                engine.execute("CALL half()", session);
            }
        });
        engine.execute("INSERT INTO u VALUES (9)", session);

        assertEquals("[[1, 1]]", rows("SELECT k, c FROM d.PUBLIC.t").toString());
        engine.shutdown();
        start();
        assertEquals(0, engine.getEngine().getWalReplayFailures().size(), "every record replays");
        assertEquals("[[1, 1]]", rows("SELECT k, c FROM d.PUBLIC.t").toString());
        assertEquals("[[5]]", rows("SELECT k FROM d.PUBLIC.made").toString());
        assertEquals("[[9]]", rows("SELECT k FROM d.PUBLIC.u").toString());
    }

    @Test
    public void aTransactionABodyOpensIsLoggedAsItCommitsAndNotWhenItRollsBack() {
        engine.execute("""
            CREATE PROCEDURE moved(keep BOOLEAN) RETURNS INT LANGUAGE SQL AS
            $$
            BEGIN
                BEGIN TRANSACTION;
                INSERT INTO t VALUES (1, 1);
                UPDATE t SET c = c + 10 WHERE k = 1;
                INSERT INTO u SELECT c FROM t;
                IF (keep) THEN
                    COMMIT;
                ELSE
                    ROLLBACK;
                END IF;
                DELETE FROM u WHERE k = 99;
                RETURN 1;
            END
            $$
            """, session);

        engine.execute("CALL moved(FALSE)", session);
        assertEquals("[]", rows("SELECT k, c FROM d.PUBLIC.t").toString());
        engine.execute("CALL moved(TRUE)", session);
        final List<String> live = rows("SELECT k, c FROM d.PUBLIC.t");
        assertEquals("[[1, 11]]", live.toString());

        restart();

        assertEquals(live, rows("SELECT k, c FROM d.PUBLIC.t"));
        assertEquals("[[11]]", rows("SELECT k FROM d.PUBLIC.u").toString());
    }

    @Test
    public void aBlockAndItsTemporaryTableReplay() {
        engine.execute("INSERT INTO u VALUES (1), (2)", session);

        engine.execute("""
            EXECUTE IMMEDIATE $$
            BEGIN
                CREATE OR REPLACE TEMPORARY TABLE scratch AS SELECT k * 2 k FROM u;
                INSERT INTO t SELECT k, (SELECT COUNT(*) FROM scratch) FROM scratch;
                TRUNCATE TABLE scratch;
                INSERT INTO t SELECT 0, COUNT(*) FROM scratch;
                DROP TABLE scratch;
            END
            $$
            """, session);
        final List<String> live = rows("SELECT k, c FROM d.PUBLIC.t ORDER BY k");
        assertEquals("[[0, 0], [2, 2], [4, 2]]", live.toString());

        restart();

        assertEquals(live, rows("SELECT k, c FROM d.PUBLIC.t ORDER BY k"));
    }

    @Test
    public void whatAnOwnersRightsBodyCreatesIsItsOwnersAfterAReplay() {
        engine.execute("CREATE ROLE maker", session);
        engine.execute("GRANT ROLE maker TO ROLE ACCOUNTADMIN", session);
        engine.execute("GRANT USAGE ON DATABASE d TO ROLE maker", session);
        engine.execute("GRANT ALL ON SCHEMA d.PUBLIC TO ROLE maker", session);
        engine.execute("USE ROLE maker", session);
        engine.execute("""
            CREATE PROCEDURE make() RETURNS INT LANGUAGE SQL EXECUTE AS OWNER AS
            $$
            BEGIN
                CREATE TABLE made_by_owner (k INT);
                RETURN 1;
            END
            $$
            """, session);
        engine.execute("USE ROLE ACCOUNTADMIN", session);
        engine.execute("USE d.PUBLIC", session);

        engine.execute("CALL make()", session);
        assertEquals("MAKER", ownerOfMade(), "the table is its creator's owner's");

        restart();

        assertEquals("MAKER", ownerOfMade());
    }
}
