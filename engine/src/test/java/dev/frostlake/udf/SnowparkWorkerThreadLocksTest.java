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
package dev.frostlake.udf;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A statement a Java handler's worker thread sends takes nothing of the engine: the handler's own thread holds it, and
 * waits for the worker. A task the statement runs, and a checkpoint of the write-ahead log that falls due in it, waited
 * for that thread, and it for them.
 */
public class SnowparkWorkerThreadLocksTest {

    private static final long PATIENCE_SECONDS = 60;

    private static final String PROCEDURE = """
        CREATE PROCEDURE handed(first VARCHAR, second VARCHAR) RETURNS VARCHAR LANGUAGE JAVA RUNTIME_VERSION = '11'
        PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' EXECUTE AS CALLER AS $$
        import com.snowflake.snowpark_java.Session;
        class H {
            public String run(final Session s, final String first, final String second) throws Exception {
                final StringBuilder out = new StringBuilder();
                final Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            s.sql(first).collect();
                            s.sql(second).collect();
                            out.append("done");
                        } catch (final RuntimeException failed) {
                            out.append("failed: ").append(failed.getMessage());
                        }
                    }
                });
                worker.setDaemon(true);
                worker.start();
                worker.join();
                return out.toString();
            }
        }
        $$
        """;

    @TempDir
    Path dir;

    private ConcurrentDatabaseEngine engine(final boolean beside, final boolean logs) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(beside));
        if (logs) {
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
            properties.setProperty(EngineConfig.PROP_DURABILITY_CHECKPOINT_INTERVAL, "1");
        }
        return new ConcurrentDatabaseEngine(new EngineConfig(properties));
    }

    private void handsOver(final boolean beside, final boolean logs) throws InterruptedException {
        final ConcurrentDatabaseEngine engine = engine(beside, logs);
        final SessionContext session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("CREATE TASK worked SCHEDULE = '60 MINUTE' AS INSERT INTO t VALUES (7)", session);
        engine.execute(PROCEDURE, session);
        final AtomicReference<Object> answered = new AtomicReference<Object>();
        final Thread caller = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answered.set(engine.executeQuery(
                        "CALL handed('INSERT INTO t VALUES (1)', 'EXECUTE TASK worked')", session).getRows().get(0)
                        .getValue(0));
                } catch (final RuntimeException failed) {
                    answered.set(failed);
                }
            }
        });
        caller.setDaemon(true);
        caller.start();
        caller.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertFalse(caller.isAlive(), "the handler waits for its worker, and the worker for nothing of the handler's");
        assertEquals("done", String.valueOf(answered.get()));
        // The engine is free: another session's change goes through, and the checkpoint owed with it.
        final SessionContext other = engine.createSession();
        engine.execute("INSERT INTO d.public.t VALUES (2)", other);
        final long patience = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (sum(engine, other) != 10L && System.nanoTime() < patience) {
            Thread.sleep(20);
        }
        assertEquals(10L, sum(engine, other));
        engine.shutdown();
        if (logs) {
            final ConcurrentDatabaseEngine recovered = engine(beside, true);
            try {
                assertEquals(10L, sum(recovered, recovered.createSession()), "the log holds it all");
            } finally {
                recovered.shutdown();
            }
        }
    }

    private static long sum(final ConcurrentDatabaseEngine engine, final SessionContext session) {
        return ((Number) engine.executeQuery("SELECT SUM(k) FROM d.public.t", session).getRows().get(0).getValue(0))
            .longValue();
    }

    @Test
    public void oneRequestAtATime() throws InterruptedException {
        handsOver(false, false);
    }

    @Test
    public void besideOtherSessions() throws InterruptedException {
        handsOver(true, false);
    }

    @Test
    public void onAnEngineThatLogs() throws InterruptedException {
        handsOver(false, true);
    }

    @Test
    public void besideOtherSessionsOnAnEngineThatLogs() throws InterruptedException {
        handsOver(true, true);
    }
}
