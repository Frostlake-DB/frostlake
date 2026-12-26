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
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DirectConnection;
import dev.frostlake.persistence.WalReplayFailure;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Sessions that create tables in a database while another session makes that database anew, over HTTP sessions and
 * in-process connections, with {@code concurrency.parallelWrites} on and off: whichever statement comes first, no
 * table is left stored under a database that is gone, so once the last database stands its names are free.
 */
public class TablesCreatedBesideDatabaseReplacedTest {

    private static final int CREATORS = 3;
    private static final int ROUNDS = 40;

    private DatabaseEngine engine;
    private ConcurrentDatabaseEngine wrapper;
    private final List<DirectConnection> connections = new ArrayList<DirectConnection>();
    private Path dir;

    @AfterEach
    public void tearDown() throws SQLException, IOException {
        close();
        if (dir != null && Files.exists(dir)) {
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                        throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(final Path left, final IOException failed)
                        throws IOException {
                    Files.deleteIfExists(left);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private void close() throws SQLException {
        for (final DirectConnection connection : connections) {
            connection.close();
        }
        connections.clear();
        if (wrapper != null) {
            wrapper.shutdown();
            wrapper = null;
        }
        if (engine != null) {
            engine.shutdown();
            engine = null;
        }
    }

    /** One client of the engine: a session over the wrapper, or a connection of its own. */
    private Object client(final boolean http) {
        if (http) {
            return wrapper.createSession();
        }
        final DirectConnection connection = new DirectConnection(engine);
        connections.add(connection);
        return connection;
    }

    /** What a client's statement answers: OK, or its refusal. */
    private String outcome(final Object client, final String sql) {
        if (client instanceof SessionContext) {
            try {
                final ExecutionResult result = wrapper.execute(sql, (SessionContext) client);
                return result.isSuccess() ? "OK" : "REFUSED " + result.getErrorMessage();
            } catch (final RuntimeException refused) {
                return "REFUSED " + refused.getMessage();
            }
        }
        try (Statement statement = ((DirectConnection) client).createStatement()) {
            statement.execute(sql);
            return "OK";
        } catch (final SQLException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    private void start(final boolean http, final boolean parallel, final Path log) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallel));
        if (log != null) {
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, log.toString());
        }
        engine = new DatabaseEngine(new EngineConfig(properties));
        if (http) {
            wrapper = ConcurrentDatabaseEngine.sharing(engine);
        }
    }

    /** The tables of the database's schema, by name. */
    private String tables() {
        final List<String> names = new ArrayList<String>();
        for (final Row row : engine.executeQuery(
                "SELECT TABLE_NAME FROM d.INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC'").getRows()) {
            names.add(String.valueOf(row.getValues().get(0)));
        }
        Collections.sort(names);
        return names.toString();
    }

    private void tablesBesideAReplacedDatabase(final boolean http, final boolean parallel, final Path log)
            throws InterruptedException, SQLException {
        final String mode = (http ? "over HTTP" : "in process") + (parallel ? ", computing beside" : "")
            + (log == null ? "" : ", logged");
        start(http, parallel, log);
        Object setup = client(http);
        assertEquals("OK", outcome(setup, "CREATE DATABASE src"), mode);
        assertEquals("OK", outcome(setup, "CREATE TABLE src.PUBLIC.t (k INT)"), mode);
        assertEquals("OK", outcome(setup, "INSERT INTO src.PUBLIC.t VALUES (1), (2)"), mode);
        assertEquals("OK", outcome(setup, "CREATE DATABASE d"), mode);

        final List<String> said = Collections.synchronizedList(new ArrayList<String>());
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < CREATORS; i++) {
            final Object creator = client(http);
            final int id = i;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    for (int round = 0; round < ROUNDS; round++) {
                        said.add(outcome(creator, "CREATE TABLE d.PUBLIC.c" + id + "_" + round
                            + " AS SELECT k FROM src.PUBLIC.t"));
                        said.add(outcome(creator,
                            "CREATE OR REPLACE TABLE d.PUBLIC.shared AS SELECT k FROM src.PUBLIC.t"));
                        said.add(outcome(creator, "CREATE TABLE IF NOT EXISTS d.PUBLIC.plain" + id + " (k INT)"));
                    }
                }
            }));
        }
        final Object replacer = client(http);
        threads.add(new Thread(new Runnable() {
            @Override
            public void run() {
                for (int round = 0; round < ROUNDS; round++) {
                    said.add(outcome(replacer, "CREATE OR REPLACE DATABASE d"));
                }
            }
        }));
        for (final Thread thread : threads) {
            thread.start();
        }
        for (final Thread thread : threads) {
            BoundedWait.join(thread);
        }

        if (log != null) {
            // What the log holds is what stands: every statement it kept can be run again, in its order.
            final String standing = tables();
            close();
            start(http, parallel, log);
            assertEquals(new ArrayList<WalReplayFailure>(), engine.getWalReplayFailures(), mode);
            assertEquals(standing, tables(), mode);
            setup = client(http);
        }
        assertEquals("OK", outcome(setup, "CREATE OR REPLACE DATABASE d"), mode);
        for (int i = 0; i < CREATORS; i++) {
            for (int round = 0; round < ROUNDS; round++) {
                assertFalse(engine.getStorageEngine().hasTable("D.PUBLIC.C" + i + "_" + round),
                    mode + ": rows are stored under a table the new database does not hold");
            }
            assertFalse(engine.getStorageEngine().hasTable("D.PUBLIC.PLAIN" + i), mode);
        }
        assertFalse(engine.getStorageEngine().hasTable("D.PUBLIC.SHARED"), mode);
        assertEquals("OK", outcome(setup, "CREATE TABLE d.PUBLIC.shared (k INT)"), mode);
        assertEquals("OK", outcome(setup, "CREATE TABLE d.PUBLIC.c0_0 AS SELECT k FROM src.PUBLIC.t"), mode);
        for (final String outcome : said) {
            assertFalse(outcome.contains("storage"), mode + ": " + outcome);
        }
        close();
    }

    @Test
    public void noTableIsLeftUnderADatabaseThatIsGone() throws InterruptedException, SQLException {
        tablesBesideAReplacedDatabase(true, true, null);
        tablesBesideAReplacedDatabase(false, true, null);
        tablesBesideAReplacedDatabase(true, false, null);
        tablesBesideAReplacedDatabase(false, false, null);
    }

    @Test
    public void theLogOfSuchSessionsRunsAgainWhole() throws InterruptedException, SQLException, IOException {
        dir = Files.createTempDirectory("tables_beside_replaced_database_test_");
        // Made first, so the engine takes the directory as its own.
        Files.createDirectories(dir.resolve("stages"));
        tablesBesideAReplacedDatabase(true, true, dir.resolve("on-http.log"));
        tablesBesideAReplacedDatabase(false, true, dir.resolve("on-direct.log"));
        tablesBesideAReplacedDatabase(true, false, dir.resolve("off-http.log"));
    }
}
