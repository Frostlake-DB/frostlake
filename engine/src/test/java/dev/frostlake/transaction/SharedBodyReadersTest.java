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

import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sessions that read one view beside each other share its body's parse tree. One whose reader cannot tell duplicate
 * rows apart has the body planned without its DISTINCT, its grouping or its UNION's check; one that counts the rows
 * meanwhile has them. The first is held in the middle of the body by a function it calls.
 */
public class SharedBodyReadersTest {

    private static final long PATIENCE_SECONDS = 60;

    /** A relation worked out while the body it stands in is planned. */
    private static final String HELD = "(WITH c AS (SELECT hold(1) AS h) SELECT h FROM c) x";

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;
    private static volatile AtomicBoolean holds;

    /** What the body calls: the first call stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        if (holds.compareAndSet(true, false)) {
            reached.countDown();
            release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        }
        return value;
    }

    private static void besideABlindReader(final String body) throws InterruptedException {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        holds = new AtomicBoolean();
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        try {
            final SessionContext first = engine.createSession();
            engine.execute("CREATE DATABASE d", first);
            engine.execute("USE d.PUBLIC", first);
            engine.execute("CREATE TABLE t (k INT)", first);
            engine.execute("INSERT INTO t VALUES (1), (1), (2), (2), (2)", first);
            engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ "
                + "class H { "
                + "public static int f(int x) throws Exception { "
                + "return dev.frostlake.transaction.SharedBodyReadersTest.hold(x); } } $$", first);
            engine.execute("CREATE VIEW v AS " + body, first);
            final SessionContext second = engine.createSession();
            engine.execute("USE d.PUBLIC", second);
            holds.set(true);
            final AtomicReference<Object> blind = new AtomicReference<Object>();
            final Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        blind.set(answer(engine, first, "SELECT MAX(k) FROM v"));
                    } catch (final Throwable failed) {
                        blind.set(failed);
                    }
                }
            });
            reader.setDaemon(true);
            reader.start();
            assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), String.valueOf(blind.get()));
            assertEquals("2", answer(engine, second, "SELECT COUNT(*) FROM v"));
            release.countDown();
            reader.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            assertEquals("2", String.valueOf(blind.get()));
        } finally {
            release.countDown();
            engine.shutdown();
        }
    }

    private static String answer(final ConcurrentDatabaseEngine engine, final SessionContext session,
                                 final String sql) {
        return String.valueOf(engine.executeQuery(sql, session).getRows().get(0).getValue(0));
    }

    @Test
    public void ofADistinctBody() throws InterruptedException {
        besideABlindReader("SELECT DISTINCT t.k FROM t JOIN " + HELD + " ON x.h = 1");
    }

    @Test
    public void ofAGroupedBody() throws InterruptedException {
        besideABlindReader("SELECT t.k FROM t JOIN " + HELD + " ON x.h = 1 GROUP BY t.k");
    }

    @Test
    public void ofAUnion() throws InterruptedException {
        besideABlindReader("SELECT t.k FROM t JOIN " + HELD + " ON x.h = 1 UNION SELECT k FROM t");
    }
}
