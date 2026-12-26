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
package dev.frostlake.transaction;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement that changes one database's objects runs beside the statements of sessions in other databases
 * ({@code concurrency.parallelWrites}): it takes its own database alone and shares the engine, so a query another
 * session is in the middle of, in another database, does not keep it waiting - while one in its own database does.
 * The query is held in the middle by a function it calls.
 */
public class DatabaseAloneBesideTest {

    private static final long PATIENCE_SECONDS = 120;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private ConcurrentDatabaseEngine engine;
    private SessionContext inA;
    private SessionContext inB;

    /** What the held query calls: it stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        inA = engine.createSession();
        for (final String database : new String[] {"a", "b"}) {
            engine.execute("CREATE DATABASE " + database, inA);
            engine.execute("USE " + database + ".PUBLIC", inA);
            engine.execute("CREATE TABLE t (k INT)", inA);
            engine.execute("INSERT INTO t VALUES (1), (2), (3)", inA);
            engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ "
                + "class H { "
                + "public static int f(int x) throws Exception { "
                + "return dev.frostlake.transaction.DatabaseAloneBesideTest.hold(x); } } $$", inA);
        }
        engine.execute("CREATE SEQUENCE b.public.hold_free", inA);
        engine.execute("USE a.PUBLIC", inA);
        inB = engine.createSession();
        engine.execute("USE b.PUBLIC", inB);
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    private Thread running(final SessionContext in, final String sql, final AtomicLong answer,
                           final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answer.set(number(in, sql));
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        thread.start();
        return thread;
    }

    @Test
    public void aChangeOfOneDatabaseDoesNotWaitForAQueryInAnother() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = running(inA, "SELECT SUM(hold(k)) FROM t", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query in database A is in the middle");

        // Each of these took the engine alone, and waited for the query to end.
        engine.execute("CREATE VIEW v AS SELECT k FROM t WHERE k > 1", inB);
        engine.execute("CREATE OR REPLACE VIEW v AS SELECT k FROM t WHERE k > 2", inB);
        engine.execute("CREATE TABLE made (k INT)", inB);
        engine.execute("CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 7; END'", inB);
        engine.execute("DROP TABLE made", inB);
        engine.execute("CREATE TABLE copied AS SELECT k FROM t WHERE k > 1", inB);
        engine.execute("CREATE OR REPLACE TABLE copied AS SELECT k FROM t", inB);
        engine.execute("CREATE TABLE cloned CLONE t", inB);
        // What a table or a view reads of another database does not make it that database's.
        engine.execute("CREATE VIEW across AS SELECT k FROM a.public.t", inB);
        engine.execute("CREATE TABLE shaped LIKE a.public.t", inB);
        assertEquals(3L, number(inB, "SELECT COUNT(*) FROM across"));
        engine.execute("BEGIN SELECT hold_free.NEXTVAL; END", inB);
        assertEquals(6L, number(inB, "SELECT (SELECT COUNT(*) FROM copied) + (SELECT COUNT(*) FROM cloned)"));
        assertEquals(1L, number(inB, "SELECT COUNT(*) FROM v"));
        assertEquals(7L, number(inB, "CALL p()"));
        assertTrue(query.isAlive(), "the query in database A is still in the middle");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get());
    }

    @Test
    public void aDatabaseIsClonedGrantedOnAndDroppedBesideAQueryInAnother() throws InterruptedException {
        engine.execute("CREATE ROLE reader", inB);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = running(inA, "SELECT SUM(hold(k)) FROM t", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query in database A is in the middle");

        // Each of these took the engine alone, and waited for the query to end.
        engine.execute("CREATE DATABASE c CLONE b", inB);
        engine.execute("GRANT USAGE ON DATABASE c TO ROLE reader", inB);
        engine.execute("GRANT ALL ON ALL SCHEMAS IN DATABASE c TO ROLE reader", inB);
        assertEquals(3L, number(inB, "SELECT COUNT(*) FROM c.public.t"));
        engine.execute("CREATE OR REPLACE DATABASE c CLONE b", inB);
        engine.execute("DROP DATABASE c", inB);
        engine.execute("CREATE DATABASE fresh", inB);
        engine.execute("DROP DATABASE IF EXISTS fresh", inB);
        assertTrue(query.isAlive(), "the query in database A is still in the middle");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get());
        assertEquals(0L, number(inA, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.DATABASES WHERE DATABASE_NAME IN ('C', 'FRESH')"));
    }

    @Test
    public void aDatabaseIsNotDroppedUnderAQueryInIt() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = running(inA, "SELECT SUM(hold(k)) FROM t", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final AtomicLong dropped = new AtomicLong();
        final Thread change = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("DROP DATABASE a", inB);
                    dropped.set(1);
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        change.start();
        change.join(300);
        assertTrue(change.isAlive(), "the DROP waits for the query that reads its database");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        change.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get(), "the query read every row of the table");
        assertEquals(1L, dropped.get());
    }

    @Test
    public void aTableThatATableOutsideReferencesIsReplacedHoldingTheEngine() {
        engine.execute("CREATE TABLE b.public.parent (k INT PRIMARY KEY)", inB);
        engine.execute("CREATE TABLE a.public.child (k INT, CONSTRAINT fk FOREIGN KEY (k) REFERENCES b.public.parent (k))",
            inA);
        // The child, in another database, loses its foreign key: the statement takes the engine for it.
        engine.execute("CREATE OR REPLACE TABLE parent AS SELECT k FROM t", inB);
        assertEquals(3L, number(inB, "SELECT COUNT(*) FROM parent"));
        engine.execute("INSERT INTO a.public.child VALUES (99)", inA);
        assertEquals(1L, number(inA, "SELECT COUNT(*) FROM a.public.child"));
    }

    @Test
    public void aDatabaseThatTablesOutsideReferenceIsDroppedHoldingTheEngine() {
        engine.execute("CREATE TABLE b.public.parent (k INT PRIMARY KEY)", inB);
        engine.execute("CREATE TABLE a.public.child (k INT, CONSTRAINT fk FOREIGN KEY (k) REFERENCES b.public.parent (k))",
            inA);
        // More than database B changes: the child loses its foreign key. The statement starts again alone.
        engine.execute("DROP DATABASE IF EXISTS b", inB);
        assertEquals(0L, number(inA, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.DATABASES WHERE DATABASE_NAME = 'B'"),
            "IF EXISTS forgave nothing: the database is gone");
        engine.execute("INSERT INTO a.public.child VALUES (5)", inA);
        assertEquals(1L, number(inA, "SELECT COUNT(*) FROM a.public.child"));
    }

    private Thread ending(final SessionContext session, final AtomicLong ended,
                          final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.endSession(session);
                    ended.set(1);
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        thread.start();
        return thread;
    }

    @Test
    public void aSessionThatLeavesTemporaryObjectsEndsBesideAQueryInAnotherDatabase() throws InterruptedException {
        final SessionContext leaving = engine.createSession();
        engine.execute("USE b.PUBLIC", leaving);
        engine.execute("CREATE TEMPORARY TABLE scratch (k INT)", leaving);
        engine.execute("INSERT INTO scratch VALUES (1)", leaving);
        engine.execute("CREATE TEMPORARY VIEW seen AS SELECT k FROM t", leaving);
        engine.execute("CREATE TEMPORARY STAGE files", leaving);
        final long number = leaving.getSettings().getSessionNumber();
        assertTrue(engine.getEngine().holdsTemporaryObjectsOf(number));

        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = running(inA, "SELECT SUM(hold(k)) FROM t", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query in database A is in the middle");

        // It took the engine alone, and waited for the query to end.
        final AtomicLong ended = new AtomicLong();
        final Thread end = ending(leaving, ended, failed);
        end.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertEquals(1L, ended.get(), "the session ended while the query in database A ran on");
        assertTrue(query.isAlive(), "the query in database A is still in the middle");
        assertFalse(engine.getEngine().holdsTemporaryObjectsOf(number), "and nothing of it is left");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get());
    }

    @Test
    public void aSessionsTemporaryObjectsAreNotDroppedUnderAQueryInTheirDatabase() throws InterruptedException {
        final SessionContext leaving = engine.createSession();
        engine.execute("USE a.PUBLIC", leaving);
        engine.execute("CREATE TEMPORARY FUNCTION twice(x INT) RETURNS INT AS 'x * 2'", leaving);
        final long number = leaving.getSettings().getSessionNumber();

        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = running(inA, "SELECT SUM(hold(k)) FROM t", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final AtomicLong ended = new AtomicLong();
        final Thread end = ending(leaving, ended, failed);
        end.join(300);
        assertTrue(end.isAlive(), "the session's end waits for the query that reads its database");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        end.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get());
        assertEquals(1L, ended.get());
        assertFalse(engine.getEngine().holdsTemporaryObjectsOf(number));
    }

    @Test
    public void aChangeOfADatabaseWaitsForAQueryInIt() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = running(inA, "SELECT SUM(hold(k)) FROM t", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final SessionContext alsoInA = engine.createSession();
        engine.execute("USE a.PUBLIC", alsoInA);
        final AtomicLong dropped = new AtomicLong();
        final Thread change = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("DROP TABLE t", alsoInA);
                    dropped.set(1);
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        change.start();
        // The table the query reads is not dropped under it, however long the query takes.
        change.join(300);
        assertTrue(change.isAlive(), "the change waits for the query that reads its database");
        assertFalse(dropped.get() == 1);

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        change.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get(), "the query read every row of the table");
        assertEquals(1L, dropped.get());
    }

    @Test
    public void aChangeThatNamesAnotherDatabaseStillTakesTheEngine() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = running(inA, "SELECT SUM(hold(k)) FROM t", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final AtomicLong made = new AtomicLong();
        final Thread change = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("CREATE STREAM across ON TABLE a.public.t", inB);
                    made.set(1);
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        change.start();
        change.join(300);
        assertTrue(change.isAlive(), "a stream on another database's table waits for every statement in flight");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        change.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(1L, made.get());
        assertEquals(0L, number(inB, "SELECT COUNT(*) FROM across"));
    }
}
