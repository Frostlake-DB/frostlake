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
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A commit that fails - the log refuses its record - leaves nothing of its statement on the thread: the thread serves
 * another session next, whose statements read and are refused as their own.
 */
public class FailedCommitCleanUpTest {

    private static final long PATIENCE_SECONDS = 60;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    @TempDir
    Path dir;

    /** A log that keeps nothing. */
    private static WalSink refusing() {
        return new WalSink() {
            @Override
            public void appendTransaction(final List<String> statements, final List<Instant> instants,
                                          final List<WalStatementContext> contexts) {
                throw new RuntimeException("The log is full.");
            }

            @Override
            public void appendedNotApplied() {
                // Nothing was appended.
            }
        };
    }

    @Test
    public void theImplicitCommitOfADdlStatement() {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("USE d.PUBLIC");
            engine.execute("CREATE TABLE t (k INT)");
            engine.execute("CREATE STREAM s ON TABLE t");
            final TransactionManager transactions = engine.getTransactionManager();
            engine.execute("BEGIN");
            engine.execute("INSERT INTO t VALUES (1)");
            transactions.getCurrentTransaction().logStatementForWal("INSERT INTO t VALUES (1)", Instant.now(), null);
            transactions.setWalSink(refusing());
            assertEquals("The log is full.", assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("CREATE TABLE c (k INT)");
            }
        }).getMessage());
            transactions.setWalSink(null);
            if (transactions.hasActiveTransaction()) {
                engine.execute("ROLLBACK");
            }
            engine.execute("INSERT INTO t VALUES (2), (3)");
            engine.execute("CREATE TABLE read_s AS SELECT k FROM s");
            assertEquals("2", String.valueOf(engine.executeQuery("SELECT COUNT(*) FROM read_s").getRows().get(0)
                .getValue(0)), "the stream is read to its end");
        } finally {
            engine.shutdown();
        }
    }

    /** A log that refuses one record, the next, and keeps what comes after it nowhere. */
    private static WalSink refusingOnce() {
        final AtomicBoolean refused = new AtomicBoolean();
        return new WalSink() {
            @Override
            public void appendTransaction(final List<String> statements, final List<Instant> instants,
                                          final List<WalStatementContext> contexts) {
                if (refused.compareAndSet(false, true)) {
                    throw new RuntimeException("The log is full.");
                }
            }

            @Override
            public void appendedNotApplied() {
                // Nothing was appended.
            }
        };
    }

    /** What the block calls after the failed statement: it stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    @Test
    public void theCommitOfABlocksStatement() throws InterruptedException {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(config);
        try {
            final SessionContext session = engine.createSession();
            engine.execute("CREATE DATABASE d", session);
            engine.execute("USE d.PUBLIC", session);
            engine.execute("CREATE TABLE t (k INT)", session);
            engine.execute("CREATE TABLE u (k INT)", session);
            engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ "
                + "class H { "
                + "public static int f(int x) throws Exception { "
                + "return dev.frostlake.transaction.FailedCommitCleanUpTest.hold(x); } } $$", session);
            engine.getEngine().getTransactionManager().setWalSink(refusingOnce());
            final AtomicReference<Object> answered = new AtomicReference<Object>();
            final Thread block = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        answered.set(engine.executeQuery("""
                            DECLARE
                              c INT DEFAULT 0;
                            BEGIN
                              BEGIN
                                INSERT INTO t VALUES (1);
                              EXCEPTION
                                WHEN OTHER THEN
                                  c := 10;
                              END;
                              SELECT :c + hold(k) INTO :c FROM (SELECT 1 AS k);
                              RETURN c;
                            END;""", session).getRows().get(0).getValue(0));
                    } catch (final Throwable failed) {
                        answered.set(failed);
                    }
                }
            });
            block.setDaemon(true);
            block.start();
            assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), String.valueOf(answered.get()));
            final SessionContext other = engine.createSession();
            final Thread beside = new Thread(new Runnable() {
                @Override
                public void run() {
                    engine.execute("INSERT INTO d.public.u VALUES (5)", other);
                }
            });
            beside.setDaemon(true);
            beside.start();
            beside.join(TimeUnit.SECONDS.toMillis(20));
            final boolean waits = beside.isAlive();
            release.countDown();
            block.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            assertFalse(waits, "the block holds nothing of the statement that failed");
            assertEquals("11", String.valueOf(answered.get()));
            assertEquals("0", String.valueOf(engine.executeQuery("SELECT COUNT(*) FROM t", session).getRows().get(0)
                .getValue(0)));
        } finally {
            release.countDown();
            engine.shutdown();
        }
    }
}
