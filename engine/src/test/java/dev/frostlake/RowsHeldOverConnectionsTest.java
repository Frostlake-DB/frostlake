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
import dev.frostlake.jdbc.DatabaseDriver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
 * In-process connections to one engine are served under the same locks as a server's sessions
 * ({@code concurrency.parallelWrites}): a DML statement sent on its own applies holding its tables' rows, and a
 * refresh of a dynamic table shares the engine, so neither waits for a query another connection is in the middle
 * of, holding the data still over another table. The query is held in the middle by a function it calls.
 */
public class RowsHeldOverConnectionsTest {

    private static final long PATIENCE_SECONDS = 120;
    private static final AtomicInteger ENGINES = new AtomicInteger();

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private String name;
    private DatabaseEngine engine;
    private Connection reader;
    private Connection writer;

    /** What the held query calls: it stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    @BeforeEach
    public void setUp() throws SQLException {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        name = "rows_held_over_connections_" + ENGINES.incrementAndGet();
        engine = new DatabaseEngine(new EngineConfig(properties));
        DatabaseDriver.registerDirectEngine(name, engine);
        reader = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
        writer = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
        tell(reader, "CREATE DATABASE d");
        tell(reader, "USE SCHEMA d.public");
        tell(writer, "USE SCHEMA d.public");
        tell(reader, "CREATE WAREHOUSE w");
        tell(reader, "CREATE TABLE read_t (k INT)");
        tell(reader, "INSERT INTO read_t VALUES (1), (2), (3)");
        tell(reader, "CREATE TABLE other_t (k INT)");
        tell(reader, "CREATE TABLE src (id INT, v INT)");
        tell(reader, "INSERT INTO src VALUES (1, 10), (2, 20)");
        tell(reader, "CREATE DYNAMIC TABLE doubled TARGET_LAG = '1 hour' WAREHOUSE = w REFRESH_MODE = INCREMENTAL AS"
            + " SELECT id, v * 2 AS v2 FROM src");
        tell(reader, "CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H { "
            + "public static int f(int x) throws Exception { "
            + "return dev.frostlake.RowsHeldOverConnectionsTest.hold(x); } } $$");
    }

    @AfterEach
    public void tearDown() throws SQLException {
        release.countDown();
        reader.close();
        writer.close();
        DatabaseDriver.unregisterDirectEngine(name);
        engine.shutdown();
    }

    private static void tell(final Connection connection, final String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long number(final Connection connection, final String sql) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    @Test
    public void aStatementAndARefreshRunBesideAQueryThatHoldsTheDataOverAnotherTable()
            throws SQLException, InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    held.set(number(reader, "SELECT SUM(hold(k)) FROM read_t"));
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        query.start();
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final long takes = EngineDataLock.rowTakes();
        final long unnamed = EngineDataLock.unnamedReads();
        tell(writer, "INSERT INTO other_t VALUES (1), (2)");
        tell(writer, "UPDATE other_t SET k = k + 10");
        tell(writer, "INSERT INTO src VALUES (3, 30)");
        assertEquals(takes + 3, EngineDataLock.rowTakes(), "each statement held its table's rows");
        tell(writer, "ALTER DYNAMIC TABLE doubled REFRESH");
        assertEquals(takes + 4, EngineDataLock.rowTakes(), "the publication held the dynamic table's rows");
        assertEquals(120L, number(writer, "SELECT SUM(v2) FROM doubled"));
        assertEquals(23L, number(writer, "SELECT SUM(k) FROM other_t"));
        assertTrue(query.isAlive(), "the query is still in the middle");
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no statement read rows it had not named");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get());
    }
}
