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

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DML statement that computes beside other sessions' statements and has to run again twice: first because a
 * table it read beside the stream was written while it computed, then because another session's transaction took the stream while
 * it computed the second time. What it computed is dropped both times, so it stores only what it reads the third
 * time: nothing, the transaction having stored the changes it listed. The other sessions act from inside a function the statement calls, and the transaction's own statement
 * stops in a function of its own before it reaches the stream, until the first statement runs again.
 */
public class RunAgainTwiceTest {

    private static final long PATIENCE_SECONDS = 20;

    private static ConcurrentDatabaseEngine shared;
    private static SessionContext writer;
    private static SessionContext holder;
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static volatile boolean streamWasHeld;
    private static volatile Thread holding;
    private static volatile CountDownLatch paused;
    private static volatile CountDownLatch resumed;

    private ConcurrentDatabaseEngine engine;

    /** What the statement's function does on its first call of the first run, and of the second. */
    public static int poke(final int value) {
        final int call = CALLS.getAndIncrement();
        try {
            if (call == 0) {
                // Another session's transaction begins a statement that will read the stream, and stops short of it.
                holding = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        shared.execute("INSERT INTO other SELECT k FROM (SELECT pause(1) x) p, s", holder);
                        shared.execute("COMMIT", holder);
                    }
                });
                holding.start();
                await(paused);
                // A third session stores a row in the table the statement read: what the statement computes is stale.
                final Thread storing = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        shared.execute("INSERT INTO side VALUES (9)", writer);
                    }
                });
                storing.start();
                BoundedWait.join(storing);
            } else if (call == 2) {
                // The statement runs again, holding the data: the transaction's statement goes on, reads the stream
                // and takes it.
                resumed.countDown();
                final Stream stream = shared.getEngine().getCatalog().getDatabase("D").getSchema("PUBLIC")
                    .getStream("S");
                final long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
                while (!streamWasHeld && System.nanoTime() < giveUp) {
                    for (final Transaction open : shared.getEngine().getTransactionManager()
                            .getActiveTransactions()) {
                        streamWasHeld = streamWasHeld || open.holdsStreamLock(stream);
                    }
                    Thread.sleep(2);
                }
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return value;
    }

    /** What the transaction's statement calls before it reaches the stream: it stops until the other runs again. */
    public static int pause(final int value) {
        paused.countDown();
        await(resumed);
        return value;
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        shared = engine;
        CALLS.set(0);
        streamWasHeld = false;
        holding = null;
        paused = new CountDownLatch(1);
        resumed = new CountDownLatch(1);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private long number(final SessionContext session, final String sql) {
        return ((Number) engine.executeQuery(sql, session).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void whatEachRunComputedIsDropped() throws InterruptedException {
        final SessionContext session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE src (k INT)", session);
        engine.execute("CREATE STREAM s ON TABLE src", session);
        engine.execute("CREATE TABLE tgt (k INT)", session);
        engine.execute("CREATE TABLE other (k INT)", session);
        engine.execute("CREATE TABLE side (k INT)", session);
        engine.execute("INSERT INTO src VALUES (1), (2)", session);
        engine.execute("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { "
            + "public static int f(int x) { return dev.frostlake.transaction.RunAgainTwiceTest.poke(x); } } $$",
            session);
        engine.execute("CREATE FUNCTION pause(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'Q.f' AS $$ "
            + "class Q { "
            + "public static int f(int x) { return dev.frostlake.transaction.RunAgainTwiceTest.pause(x); } } $$",
            session);
        writer = engine.createSession();
        engine.execute("USE d.PUBLIC", writer);
        holder = engine.createSession();
        engine.execute("USE d.PUBLIC", holder);
        // The transaction that takes the stream later begins here: it lists the changes captured so far.
        engine.execute("BEGIN", holder);

        engine.execute("INSERT INTO tgt SELECT poke(k) FROM s WHERE k NOT IN (SELECT k FROM side)", session);
        final Thread other = holding;
        if (other != null) {
            BoundedWait.join(other);
        }

        assertTrue(streamWasHeld, "the other session's transaction took the stream while the statement ran again");
        assertEquals(2L, number(session, "SELECT COUNT(*) FROM other"), "the transaction stored the two changes");
        assertEquals(0L, number(session, "SELECT COUNT(*) FROM tgt"),
            "the statement stored what an earlier run of it had computed, which the transaction stored too");
        assertEquals(0L, number(session, "SELECT COUNT(*) FROM s"), "the transaction consumed the changes");
    }
}
