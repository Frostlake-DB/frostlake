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
package dev.frostlake.features;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.jdbc.DatabaseDriver;
import dev.frostlake.metastore.model.DynamicTable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A refresh sent over an in-process connection computes with the engine let go as one sent by a session of the
 * concurrent engine does: another connection's query and INSERT run while it computes, and the table holds the
 * refresh as of its look. An engine that serves no client under its locks - statements sent to the engine itself,
 * one at a time - has nobody to let the engine go for, and refreshes as before.
 */
public class DynamicTableRefreshBesideOverConnectionsTest {

    private static final AtomicInteger ENGINES = new AtomicInteger();
    private static final String LATEST_ROWS = "SELECT id, k, v FROM latest ORDER BY id";

    private static String tell(final Connection connection, final String sql) throws SQLException {
        final StringBuilder out = new StringBuilder();
        try (Statement statement = connection.createStatement()) {
            if (statement.execute(sql)) {
                try (java.sql.ResultSet rows = statement.getResultSet()) {
                    while (rows.next()) {
                        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                            out.append(rows.getString(i)).append('|');
                        }
                        out.append(' ');
                    }
                }
            }
        }
        return out.toString().trim();
    }

    private static void build(final Connection making) throws SQLException {
        RefreshBesideEngine.assumeRefreshesAreNotAllChecked();
        tell(making, "CREATE DATABASE rb_db");
        tell(making, "USE SCHEMA rb_db.public");
        tell(making, "CREATE WAREHOUSE rb_wh");
        tell(making, "CREATE TABLE src (id INT, k VARCHAR, v INT)");
        tell(making, "INSERT INTO src VALUES (1, 'a', 10), (2, 'a', 20), (3, 'b', 30)");
        tell(making, "CREATE DYNAMIC TABLE latest TARGET_LAG = '1 hour' WAREHOUSE = rb_wh REFRESH_MODE = INCREMENTAL"
            + " AS SELECT id, k, v FROM src QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY id DESC)");
        tell(making, "INSERT INTO src VALUES (4, 'b', 40), (5, 'c', 50)");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anotherConnectionsStatementsRunWhileAConnectionsRefreshComputes(final boolean parallelWrites)
            throws SQLException, InterruptedException {
        final Properties properties = new Properties();
        RefreshBesideEngine.keepLog(properties);
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final String name = "dynamic_table_refresh_beside_" + ENGINES.incrementAndGet();
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        final RefreshBesideWatch watch = new RefreshBesideWatch();
        engine.getExecutor().listenToRefreshesBeside(watch);
        DatabaseDriver.registerDirectEngine(name, engine);
        try (Connection refreshing = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
             Connection other = DriverManager.getConnection("jdbc:frostlake:direct:" + name)) {
            build(refreshing);
            tell(other, "USE SCHEMA rb_db.public");
            final String[] read = new String[2];
            watch.during("LATEST", new Runnable() {
                @Override
                public void run() {
                    try {
                        read[0] = tell(other, LATEST_ROWS);
                        read[1] = tell(other, "INSERT INTO src VALUES (6, 'a', 60)");
                    } catch (final SQLException refused) {
                        throw new IllegalStateException(refused);
                    }
                }
            });
            tell(refreshing, "ALTER DYNAMIC TABLE latest REFRESH");
            watch.finish();
            assertEquals("2|a|20| 3|b|30|", read[0]);
            assertEquals("", read[1]);
            assertEquals(Arrays.asList("computing LATEST", "published LATEST"), watch.events());
            assertEquals("2|a|20| 4|b|40| 5|c|50|", tell(refreshing, LATEST_ROWS));
            tell(refreshing, "ALTER DYNAMIC TABLE latest REFRESH");
            assertEquals("4|b|40| 5|c|50| 6|a|60|", tell(refreshing, LATEST_ROWS));
        } finally {
            DatabaseDriver.unregisterDirectEngine(name);
            engine.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshThatCannotWaitPublishesAndTheComputationIsDiscarded(final boolean parallelWrites)
            throws SQLException, InterruptedException {
        final Properties properties = new Properties();
        RefreshBesideEngine.keepLog(properties);
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final String name = "dynamic_table_refresh_beside_" + ENGINES.incrementAndGet();
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        final RefreshBesideWatch watch = new RefreshBesideWatch();
        engine.getExecutor().listenToRefreshesBeside(watch);
        DatabaseDriver.registerDirectEngine(name, engine);
        try (Connection refreshing = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
             Connection other = DriverManager.getConnection("jdbc:frostlake:direct:" + name)) {
            build(refreshing);
            tell(other, "USE SCHEMA rb_db.public");
            // A statement sent to the engine itself holds the engine with nothing to let it go by: its refresh
            // does not wait for the computation, reads the keys the computation reads, and publishes.
            watch.during("LATEST", new Runnable() {
                @Override
                public void run() {
                    try {
                        tell(other, "INSERT INTO src VALUES (6, 'a', 60)");
                    } catch (final SQLException refused) {
                        throw new IllegalStateException(refused);
                    }
                    engine.executeQuery("ALTER DYNAMIC TABLE rb_db.public.latest REFRESH");
                }
            });
            tell(refreshing, "ALTER DYNAMIC TABLE latest REFRESH");
            watch.finish();
            assertEquals(Arrays.asList("computing LATEST", "discarded LATEST: the table was refreshed meanwhile"),
                watch.events());
            assertEquals("4|b|40| 5|c|50| 6|a|60|", tell(refreshing, LATEST_ROWS));
            final DynamicTable latest = engine.getCatalog().getDatabase("RB_DB").getSchema("PUBLIC")
                .getDynamicTable("LATEST");
            assertEquals(1L, latest.getRefreshesDiscarded());
            assertEquals(0L, latest.getRefreshesComputedBeside());
            // The keys the table keeps are right for the refreshes that follow.
            tell(other, "INSERT INTO src VALUES (7, 'a', 70), (8, 'b', 80)");
            tell(other, "DELETE FROM src WHERE id = 5");
            watch.clear();
            tell(refreshing, "ALTER DYNAMIC TABLE latest REFRESH");
            assertEquals(Arrays.asList("computing LATEST", "published LATEST"), watch.events());
            assertEquals("7|a|70| 8|b|80|", tell(refreshing, LATEST_ROWS));
            assertEquals("DELTA", latest.getLastRefreshPath());
            assertEquals(tell(refreshing, "SELECT id, k, v FROM src QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k"
                + " ORDER BY id DESC)"), tell(refreshing, "SELECT * FROM latest"));
        } finally {
            DatabaseDriver.unregisterDirectEngine(name);
            engine.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anEngineThatServesNoClientUnderItsLocksRefreshesHoldingItself(final boolean parallelWrites) {
        final Properties properties = new Properties();
        RefreshBesideEngine.keepLog(properties);
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        final RefreshBesideWatch watch = new RefreshBesideWatch();
        engine.getExecutor().listenToRefreshesBeside(watch);
        try {
            engine.executeQuery("CREATE DATABASE rb_db");
            engine.executeQuery("USE SCHEMA rb_db.public");
            engine.executeQuery("CREATE TABLE src (id INT, k VARCHAR, v INT)");
            engine.executeQuery("INSERT INTO src VALUES (1, 'a', 10), (2, 'a', 20), (3, 'b', 30)");
            engine.executeQuery("CREATE DYNAMIC TABLE latest TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH"
                + " REFRESH_MODE = INCREMENTAL AS SELECT id, k, v FROM src QUALIFY 1 = ROW_NUMBER() OVER"
                + " (PARTITION BY k ORDER BY id DESC)");
            engine.executeQuery("INSERT INTO src VALUES (4, 'b', 40), (5, 'c', 50)");
            engine.executeQuery("ALTER DYNAMIC TABLE latest REFRESH");
            assertEquals(Arrays.asList(), watch.events());
            assertEquals("DELTA", engine.getCatalog().getDatabase("RB_DB").getSchema("PUBLIC")
                .getDynamicTable("LATEST").getLastRefreshPath());
            assertEquals(3, engine.executeQuery("SELECT * FROM latest").getRows().size());
        } finally {
            engine.shutdown();
        }
    }
}
