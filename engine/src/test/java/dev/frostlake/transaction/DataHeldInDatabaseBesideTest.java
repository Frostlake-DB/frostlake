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
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DML statement that holds the data (one that calls a system function is not computed beside others), a
 * session's own temporary table as it is stored or dropped, a task suspended or resumed and a role's grant on a
 * database or a schema hold their database alone and share the data ({@code concurrency.parallelWrites}): such
 * statements in other databases run beside them, those in the same database wait, and one that reaches into a
 * database another holds runs again holding all of the data. The statements run as blocks, whose statements are
 * judged one by one; the held one is kept in the middle by a function it calls.
 */
public class DataHeldInDatabaseBesideTest {

    private static final long PATIENCE_SECONDS = 120;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private ConcurrentDatabaseEngine engine;
    private SessionContext inA;
    private SessionContext inB;
    private SessionContext alsoInA;

    /** What the held statement calls: it stays here until the test lets it go on. */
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
            engine.execute("CREATE TABLE copied (k INT)", inA);
            engine.execute("INSERT INTO t VALUES (1), (2), (3)", inA);
            engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ "
                + "class H { "
                + "public static int f(int x) throws Exception { "
                + "return dev.frostlake.transaction.DataHeldInDatabaseBesideTest.hold(x); } } $$", inA);
            engine.execute("CREATE FUNCTION same(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'S.f' AS $$ "
                + "class S { "
                + "public static int f(int x) { return x; } } $$", inA);
        }
        engine.execute("CREATE VIEW a.public.over_b AS SELECT k FROM b.public.t", inA);
        engine.execute("CREATE TASK b.public.tick SCHEDULE = '60 MINUTE' AS SELECT 1", inA);
        engine.execute("CREATE ROLE reader", inA);
        engine.execute("USE a.PUBLIC", inA);
        inB = engine.createSession();
        engine.execute("USE b.PUBLIC", inB);
        alsoInA = engine.createSession();
        engine.execute("USE a.PUBLIC", alsoInA);
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    private Thread running(final SessionContext in, final String sql, final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute(sql, in);
                } catch (final Throwable e) {
                    failed.compareAndSet(null, e);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private Thread heldInA(final AtomicReference<Throwable> failed) throws InterruptedException {
        final Thread held = running(inA, "BEGIN INSERT INTO copied SELECT hold(k) FROM t WHERE SYSTEM$TYPEOF(k) IS NOT NULL; END;", failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the statement in database A is in the middle");
        return held;
    }

    @Test
    public void aDmlStatementThatHoldsTheDataRunsBesideOneInAnotherDatabase() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread held = heldInA(failed);
        final Thread beside = running(inB, "BEGIN INSERT INTO copied SELECT same(k) FROM t WHERE SYSTEM$TYPEOF(k) IS NOT NULL; END;", failed);
        beside.join(TimeUnit.SECONDS.toMillis(30));
        assertFalse(beside.isAlive(), "the statement in database B ended while the one in A ran on");
        assertTrue(held.isAlive());
        release.countDown();
        held.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(3L, number(inA, "SELECT COUNT(*) FROM a.public.copied"));
        assertEquals(3L, number(inA, "SELECT COUNT(*) FROM b.public.copied"));
    }

    @Test
    public void aDmlStatementInTheSameDatabaseWaits() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread held = heldInA(failed);
        final Thread waiting = running(alsoInA, "BEGIN INSERT INTO copied SELECT same(k) FROM t WHERE SYSTEM$TYPEOF(k) IS NOT NULL; END;", failed);
        waiting.join(300);
        assertTrue(waiting.isAlive(), "a statement that changes database A waits for the one that holds it");
        release.countDown();
        held.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        waiting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, number(inA, "SELECT COUNT(*) FROM a.public.copied"));
    }

    @Test
    public void aStatementThatReachesADatabaseHeldElsewhereRunsAgainOverWhatItsHolderLeft()
            throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        // Database B is held, in the middle of a statement that doubles its table.
        final Thread held = running(inB, "BEGIN INSERT INTO t SELECT hold(k) FROM t WHERE SYSTEM$TYPEOF(k) IS NOT NULL; END;", failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
        // A statement in A reads B through a view: it meets B held, lets A go, and runs again holding all of the
        // data once B's statement has ended.
        final Thread reaching = running(inA, "BEGIN INSERT INTO copied SELECT same(k) FROM over_b WHERE SYSTEM$TYPEOF(k) IS NOT NULL; END;", failed);
        reaching.join(300);
        assertTrue(reaching.isAlive(), "it waits for the statement that holds B");
        assertEquals(3L, number(alsoInA, "SELECT COUNT(*) FROM t"), "and holds nothing of A meanwhile");
        release.countDown();
        held.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        reaching.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, number(inA, "SELECT COUNT(*) FROM b.public.t"));
        assertEquals(6L, number(inA, "SELECT COUNT(*) FROM a.public.copied"), "it ran once, over what B's left");
    }

    @Test
    public void aTaskOfAnotherDatabaseIsResumedAndSuspendedBeside() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread held = heldInA(failed);
        final Thread beside = running(inB, "BEGIN ALTER TASK tick RESUME; ALTER TASK tick SUSPEND; END;", failed);
        beside.join(TimeUnit.SECONDS.toMillis(30));
        assertFalse(beside.isAlive(), "the task of database B was resumed and suspended while A's statement ran on");
        assertTrue(held.isAlive());
        release.countDown();
        held.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        final ResultSet tasks = engine.executeQuery("SHOW TASKS LIKE 'TICK' IN DATABASE b", inB);
        assertEquals("suspended", String.valueOf(tasks.getRows().get(0).getValues().get(tasks.getColumnIndex("state"))));
    }

    @Test
    public void aGrantOnAnotherDatabaseRunsBesideAndOneOnTheHeldDatabaseWaits() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread held = heldInA(failed);
        final Thread beside = running(inB, """
            BEGIN
              GRANT USAGE ON ALL SCHEMAS IN DATABASE b TO ROLE reader;
              GRANT USAGE ON DATABASE b TO ROLE reader;
              GRANT CREATE TABLE ON SCHEMA public TO ROLE reader;
            END;""", failed);
        beside.join(TimeUnit.SECONDS.toMillis(30));
        assertFalse(beside.isAlive(), "the grants on database B were made while A's statement ran on");
        final Thread waiting = running(inB, "BEGIN GRANT USAGE ON DATABASE a TO ROLE reader; END;", failed);
        waiting.join(300);
        assertTrue(waiting.isAlive(), "a grant on database A waits for the statement that holds it");
        release.countDown();
        held.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        waiting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(4, engine.executeQuery("SHOW GRANTS TO ROLE reader", inB).getRows().size(),
            "each grant was made once");
    }

    @Test
    public void aSessionsTemporaryTableIsStoredAndDroppedBesideAStatementInAnotherDatabase()
            throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread held = heldInA(failed);
        final Thread temporary = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("BEGIN CREATE TEMPORARY TABLE scratch (k INT); END;", inB);
                    engine.execute("BEGIN INSERT INTO scratch VALUES (7); END;", inB);
                    engine.execute("BEGIN CREATE TEMPORARY TABLE made AS SELECT k FROM t; END;", inB);
                    engine.execute("BEGIN DROP TABLE scratch; END;", inB);
                } catch (final Throwable e) {
                    failed.compareAndSet(null, e);
                }
            }
        });
        temporary.setDaemon(true);
        temporary.start();
        temporary.join(TimeUnit.SECONDS.toMillis(30));
        assertFalse(temporary.isAlive(), "the temporary tables of database B were made while A's statement ran on");
        release.countDown();
        held.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(3L, number(inB, "SELECT COUNT(*) FROM made"));
    }
}
