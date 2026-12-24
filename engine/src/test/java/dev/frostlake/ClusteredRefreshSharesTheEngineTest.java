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
package dev.frostlake;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.DynamicTable;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A read of a clustered dynamic table filtered on its key - which reads the refresh's rows grouped by the key, laid
 * out by the first such reader - beside a refresh that shares the engine ({@code concurrency.parallelWrites}): the
 * reader takes one refresh whole, grouped or not, a publication waits for a reader that holds the data, and a
 * reader that read without holding it reads again, the rows of the new refresh grouped anew. The query is held in
 * the middle by a function it calls.
 */
public class ClusteredRefreshSharesTheEngineTest {

    private static final long PATIENCE_SECONDS = 120;
    private static final String ON_THE_KEY = "SELECT SUM(v) FROM dt WHERE k = 'a'";

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;
    private static final AtomicInteger CALLS = new AtomicInteger();

    private ConcurrentDatabaseEngine engine;
    private SessionContext reader;
    private SessionContext writer;

    /** What the held query calls: its first call stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        CALLS.incrementAndGet();
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        CALLS.set(0);
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        reader = engine.createSession();
        engine.execute("CREATE DATABASE d", reader);
        engine.execute("USE d.PUBLIC", reader);
        engine.execute("CREATE WAREHOUSE w", reader);
        engine.execute("CREATE TABLE tracked (k INT)", reader);
        engine.execute("CREATE STREAM tracked_s ON TABLE tracked", reader);
        engine.execute("CREATE TABLE t (id INT, k VARCHAR, v INT)", reader);
        engine.execute("INSERT INTO t SELECT SEQ4(), IFF(SEQ4() % 2 = 0, 'a', 'b'), 1 FROM TABLE(GENERATOR(ROWCOUNT => 40))",
            reader);
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = w REFRESH_MODE = INCREMENTAL"
            + " CLUSTER BY (k) AS SELECT id, k, v FROM t", reader);
        engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H { "
            + "public static int f(int x) throws Exception { "
            + "return dev.frostlake.ClusteredRefreshSharesTheEngineTest.hold(x); } } $$", reader);
        engine.execute("CREATE FUNCTION hold_beside(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$"
            + " class H { public static int f(int x) throws Exception { "
            + "return dev.frostlake.ClusteredRefreshSharesTheEngineTest.hold(x); } } $$", reader);
        writer = engine.createSession();
        engine.execute("USE d.PUBLIC", writer);
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    private void say(final String sql) {
        final ExecutionResult result = engine.execute(sql, writer);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private Thread heldQuery(final String sql, final AtomicLong answer, final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answer.set(number(reader, sql));
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        thread.start();
        return thread;
    }

    @Test
    public void aPublicationWaitsForAReadOnTheKeyThatHoldsTheData() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        assertEquals(20L, number(writer, ON_THE_KEY));
        final long laidOut = DynamicTable.rowsGrouped();
        say("INSERT INTO t VALUES (100, 'a', 1), (101, 'a', 1), (102, 'b', 1)");
        final Thread query = heldQuery("SELECT SUM(hold(v)) + (SELECT COUNT(*) FROM tracked_s) FROM dt WHERE k = 'a'",
            held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final Thread refresh = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    say("ALTER DYNAMIC TABLE dt REFRESH");
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        refresh.start();
        final DynamicTable table = engine.getEngine().getCatalog().getDatabase("D").getSchema("PUBLIC")
            .getDynamicTable("DT");
        final long patience = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!table.rowsLock().hasQueuedThreads() && System.nanoTime() < patience) {
            Thread.sleep(5);
        }
        assertTrue(table.rowsLock().hasQueuedThreads(), "the publication waits for the rows the query reads");
        // A reader that holds nothing reads the refresh that stands, grouped as the first reader laid it out.
        final SessionContext later = engine.createSession();
        engine.execute("USE d.PUBLIC", later);
        assertEquals(20L, number(later, ON_THE_KEY));
        assertEquals(laidOut, DynamicTable.rowsGrouped(), "the rows of that refresh were laid out once");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        refresh.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(20L, held.get(), "the query read the refresh that stood, whole");
        assertEquals(22L, number(writer, ON_THE_KEY));
        assertEquals(laidOut + 1, DynamicTable.rowsGrouped(), "the new refresh's rows are laid out by their reader");
        assertEquals(number(writer, "SELECT HASH_AGG(id, k, v) FROM t"),
            number(writer, "SELECT HASH_AGG(id, k, v) FROM dt"));
    }

    @Test
    public void aReadOnTheKeyWithoutTheDataReadsAgainTheRefreshPublishedMeanwhile() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        // Written before the query begins: what the query finds moved is the dynamic table, not its input.
        say("INSERT INTO t VALUES (100, 'a', 1), (101, 'a', 1), (102, 'b', 1)");
        final Thread query = heldQuery("SELECT SUM(hold_beside(v)) FROM dt WHERE k = 'a'", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        say("ALTER DYNAMIC TABLE dt REFRESH");
        assertEquals(22L, number(writer, ON_THE_KEY));
        assertTrue(query.isAlive(), "the query is still in the middle");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(22L, held.get(), "the query answers by the refresh published meanwhile");
        assertEquals(42, CALLS.get(), "twenty rows of the key read, then the twenty-two read again");
    }
}
