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

package dev.frostlake.jdbc;

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A transaction a thread began through the engine itself and another thread ended is no transaction of the first
 * thread's any more: the statement it sends next - through the engine or through a connection - runs in none,
 * and what it writes is committed as it ends.
 */
public class EndedElsewhereBindingTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        assertTrue(engine.execute("CREATE DATABASE d").isSuccess());
        assertTrue(engine.execute("USE SCHEMA d.PUBLIC").isSuccess());
        assertTrue(engine.execute("CREATE TABLE t (v INT)").isSuccess());
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private static long count(final Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    /** Runs work on another thread and waits for it; what it failed with is rethrown. */
    private static void onAnotherThread(final Runnable work) throws InterruptedException {
        final Throwable[] failed = new Throwable[1];
        final Thread other = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    work.run();
                } catch (final RuntimeException | Error thrown) {
                    failed[0] = thrown;
                }
            }
        }, "another-thread");
        other.setDaemon(true);
        other.start();
        BoundedWait.join(other);
        if (failed[0] != null) {
            throw new AssertionError("the other thread failed", failed[0]);
        }
    }

    /** This thread begins a transaction through the engine and writes a row; another thread commits it. */
    private Long begunHereAndCommittedElsewhere() throws InterruptedException {
        assertTrue(engine.execute("BEGIN").isSuccess());
        assertTrue(engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)").isSuccess());
        final Long begun = engine.getTransactionManager().getCurrentTransactionId();
        assertNotNull(begun);
        onAnotherThread(new Runnable() {
            @Override
            public void run() {
                engine.getTransactionManager().setCurrentTransaction(begun);
                assertTrue(engine.execute("COMMIT").isSuccess());
            }
        });
        assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(), "the transaction has ended");
        return begun;
    }

    @Test
    public void aConnectionsStatementDoesNotRunInATransactionAnotherThreadEnded() throws Exception {
        begunHereAndCommittedElsewhere();
        try (DirectConnection connection = new DirectConnection(engine);
             Statement statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate("INSERT INTO d.PUBLIC.t VALUES (2)"));
            assertFalse(engine.getTransactionManager().hasActiveTransaction(),
                "the connection's statement committed as it ended");
            assertEquals(2L, count(statement));
        }
        rowsAreCommitted(2L);
    }

    @Test
    public void theEnginesOwnStatementDoesNotRunInATransactionAnotherThreadEnded() throws Exception {
        begunHereAndCommittedElsewhere();
        assertTrue(engine.execute("INSERT INTO d.PUBLIC.t VALUES (2)").isSuccess());
        assertNull(engine.getTransactionManager().getCurrentTransactionId(),
            "the statement ran in no transaction and committed as it ended");
        rowsAreCommitted(2L);
        // The thread begins and ends a transaction of its own as before.
        assertTrue(engine.execute("BEGIN").isSuccess());
        assertTrue(engine.execute("INSERT INTO d.PUBLIC.t VALUES (3)").isSuccess());
        assertTrue(engine.execute("ROLLBACK").isSuccess());
        rowsAreCommitted(2L);
    }

    @Test
    public void aTransactionAConnectionTookAndEndedOnAnotherThreadIsNoneOfTheFirstThreads() throws Exception {
        assertTrue(engine.execute("BEGIN").isSuccess());
        try (DirectConnection connection = new DirectConnection(engine);
             Statement statement = connection.createStatement()) {
            // The connection's statement runs in the transaction this thread began, and keeps it as its session's.
            assertEquals(1, statement.executeUpdate("INSERT INTO d.PUBLIC.t VALUES (1)"));
            onAnotherThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        statement.execute("COMMIT");
                    } catch (final SQLException refused) {
                        throw new IllegalStateException(refused);
                    }
                }
            });
            assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(), "the transaction has ended");
            assertTrue(engine.execute("INSERT INTO d.PUBLIC.t VALUES (2)").isSuccess());
            assertNull(engine.getTransactionManager().getCurrentTransactionId(),
                "the engine's own statement ran in no transaction and committed as it ended");
        }
        rowsAreCommitted(2L);
    }

    /** What another thread reads through a connection of its own: only what is committed. */
    private void rowsAreCommitted(final long expected) throws InterruptedException {
        final long[] read = new long[1];
        onAnotherThread(new Runnable() {
            @Override
            public void run() {
                try (DirectConnection reading = new DirectConnection(engine);
                     Statement statement = reading.createStatement()) {
                    read[0] = count(statement);
                } catch (final SQLException refused) {
                    throw new IllegalStateException(refused);
                }
            }
        });
        assertEquals(expected, read[0], "rows another thread reads as committed");
    }
}
