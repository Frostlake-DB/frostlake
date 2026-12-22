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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The stages of a flow chain in a procedure's body read the results of the chain's own earlier stages, whatever other
 * sessions run the same body meanwhile: the sessions share the body's parse tree.
 */
public class FlowChainSessionsTest {

    private static final int SESSIONS = 6;
    private static final int CALLS = 300;
    private static final long PATIENCE_SECONDS = 240;

    @Test
    public void eachSessionReadsItsOwnStages() throws InterruptedException {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        try {
            final SessionContext maker = engine.createSession();
            engine.execute("CREATE DATABASE d", maker);
            engine.execute("USE d.PUBLIC", maker);
            engine.execute("CREATE PROCEDURE chained(v INT) RETURNS INT LANGUAGE SQL AS 'DECLARE r INT; BEGIN "
                + "SELECT :v AS x ->> SELECT x + 1 AS x FROM $1 ->> SELECT x + 1 AS x FROM $1; "
                + "SELECT x INTO :r FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())); RETURN r; END'", maker);
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
            final List<Thread> threads = new ArrayList<Thread>();
            for (int i = 0; i < SESSIONS; i++) {
                threads.add(caller(engine, i, start, failed));
            }
            start.countDown();
            for (final Thread thread : threads) {
                thread.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
                assertFalse(thread.isAlive());
            }
            assertNull(failed.get(), String.valueOf(failed.get()));
        } finally {
            engine.shutdown();
        }
    }

    private static Thread caller(final ConcurrentDatabaseEngine engine, final int number, final CountDownLatch start,
                                 final AtomicReference<Throwable> failed) {
        final SessionContext session = engine.createSession();
        engine.execute("USE d.PUBLIC", session);
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    BoundedWait.await(start);
                    for (int call = 0; call < CALLS && failed.get() == null; call++) {
                        final int given = number * 100000 + call;
                        final String answered = String.valueOf(engine.executeQuery("CALL chained(" + given + ")",
                            session).getRows().get(0).getValue(0));
                        if (!String.valueOf(given + 2).equals(answered)) {
                            throw new AssertionError("chained(" + given + ") answered " + answered);
                        }
                    }
                } catch (final Throwable wrong) {
                    failed.compareAndSet(null, wrong);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
