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
package dev.frostlake.task;

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.jdbc.DatabaseDriver;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A caller that drives the engine itself, {@code DatabaseEngine.execute} with no connection and no session of a
 * wrapper, has nobody who could let a lock go while its statement waited: its statements do not wait for the tables
 * the open transactions of the engine's in-process connections hold, and are not refused there (see
 * {@code TableLockGate}). An EXECUTE TASK such a caller sends runs the task's statement as the caller's own: it
 * ends as the same statement sent plainly ends, at once and with no refusal. Where a session or a connection sends
 * it, and where the scheduler starts the run, the task's statement waits for the holder.
 *
 * <p>Each case runs with sessions' statements one at a time and computed beside each other.
 */
public class ExecuteTaskByDirectCallerTest {

    private static final AtomicInteger ENGINES = new AtomicInteger();

    /** A statement's rows over a connection, each cell followed by a bar. */
    private static String tell(final Connection connection, final String sql) throws SQLException {
        final StringBuilder out = new StringBuilder();
        try (Statement statement = connection.createStatement()) {
            if (statement.execute(sql)) {
                final ResultSet rows = statement.getResultSet();
                final int columns = rows.getMetaData().getColumnCount();
                while (rows.next()) {
                    for (int i = 1; i <= columns; i++) {
                        out.append(rows.getString(i)).append('|');
                    }
                }
            }
        }
        return out.toString();
    }

    /**
     * Sends a statement to the engine itself on a thread of its own, and waits for its end: a statement that waited
     * for the open transaction would not end, and fails the test there.
     *
     * @return its refusal, or null
     */
    private static String direct(final DatabaseEngine engine, final String sql) throws InterruptedException {
        final AtomicReference<String> refusal = new AtomicReference<String>();
        final Thread caller = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final ExecutionResult result = engine.execute(sql);
                    if (!result.isSuccess()) {
                        refusal.set(result.getErrorMessage());
                    }
                } catch (final RuntimeException refused) {
                    refusal.set(String.valueOf(refused.getMessage()));
                }
            }
        }, "direct-caller");
        caller.start();
        BoundedWait.join(caller);
        return refusal.get();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTaskItExecutesEndsAsItsOwnStatementDoesBesideAnOpenTransaction(final boolean parallelWrites)
            throws InterruptedException, SQLException {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final String name = "execute_task_direct_caller_" + ENGINES.incrementAndGet();
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        DatabaseDriver.registerDirectEngine(name, engine);
        try (Connection holding = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
             Connection looking = DriverManager.getConnection("jdbc:frostlake:direct:" + name)) {
            tell(looking, "CREATE DATABASE etd_db");
            tell(looking, "USE SCHEMA etd_db.public");
            tell(holding, "USE SCHEMA etd_db.public");
            tell(looking, "CREATE TABLE t (id INT, v INT, w INT)");
            tell(looking, "INSERT INTO t VALUES (1, 1, 0), (2, 2, 0)");
            tell(looking, "CREATE TASK bump AS UPDATE etd_db.public.t SET w = w + 10 WHERE id = 2");
            tell(holding, "BEGIN");
            tell(holding, "UPDATE t SET v = v + 1 WHERE id = 1");
            assertEquals("T|HOLDING|", lockOnT(looking), "the transaction holds the table");

            assertNull(direct(engine, "UPDATE etd_db.public.t SET w = w + 5 WHERE id = 2"),
                "the caller's own statement neither waits nor is refused");
            assertNull(direct(engine, "EXECUTE TASK etd_db.public.bump"),
                "the task it executes neither waits nor is refused");

            assertEquals("SUCCEEDED|", tell(looking, """
                SELECT STATE FROM TABLE(etd_db.INFORMATION_SCHEMA.TASK_HISTORY(TASK_NAME => 'BUMP'))
                """), "the run ended as the statement did");
            assertEquals("2|2|15|", tell(looking, "SELECT id, v, w FROM t WHERE id = 2"),
                "both wrote the row the transaction left alone");
            tell(holding, "COMMIT");
            assertEquals("1|2|0|2|2|15|", tell(looking, "SELECT id, v, w FROM t ORDER BY id"));
        } finally {
            DatabaseDriver.unregisterDirectEngine(name);
            engine.shutdown();
        }
    }

    /** The table lock SHOW LOCKS lists, as {@code resource|status|}. */
    private static String lockOnT(final Connection looking) throws SQLException {
        final StringBuilder out = new StringBuilder();
        try (Statement statement = looking.createStatement();
             ResultSet rows = statement.executeQuery("SHOW LOCKS IN ACCOUNT")) {
            while (rows.next()) {
                final String resource = rows.getString("resource");
                out.append(resource.substring(resource.lastIndexOf('.') + 1)).append('|')
                    .append(rows.getString("status")).append('|');
            }
        }
        return out.toString();
    }
}
