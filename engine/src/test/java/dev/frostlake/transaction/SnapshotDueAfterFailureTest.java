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
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table whose rows a failed commit or a failed statement wrote and took back is due no time-travel snapshot: the
 * thread's next statement, another session's on a request thread, takes none of it, so no point in time is added to a
 * table no statement changed.
 */
public class SnapshotDueAfterFailureTest {

    /** The engine whose running statement's transaction {@link #failTheCommitOfTheStatement} fails. */
    private static volatile DatabaseEngine hooked;

    private ConcurrentDatabaseEngine shared;
    private DatabaseEngine alone;

    @AfterEach
    public void tearDown() {
        if (shared != null) {
            shared.shutdown();
        }
        if (alone != null) {
            alone.shutdown();
        }
    }

    private static EngineConfig config(final boolean parallelWrites, final boolean deferredApply) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, String.valueOf(deferredApply));
        return new EngineConfig(properties);
    }

    /** Leaves work for the end of the one open transaction that fails once the transaction's rows are written. */
    private static void failTheCommit(final DatabaseEngine engine) {
        Transaction open = null;
        for (final Transaction each : engine.getTransactionManager().getActiveTransactions()) {
            assertNull(open, "one transaction is open");
            open = each;
        }
        open.onOutcome(new TransactionOutcome() {
            @Override
            public void committed() {
                throw new IllegalStateException("the end failed");
            }

            @Override
            public void rolledBack() {
                // Nothing to take back.
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theNextRequestOfTheThreadSnapshotsNothingAfterAFailedCommit(final boolean parallelWrites) {
        shared = new ConcurrentDatabaseEngine(config(parallelWrites, true));
        final SessionContext writer = shared.createSession();
        final SessionContext reader = shared.createSession();
        shared.execute("CREATE DATABASE d", writer);
        shared.execute("CREATE TABLE d.PUBLIC.x (i INT)", writer);
        shared.execute("CREATE TABLE d.PUBLIC.y (i INT)", writer);
        shared.execute("INSERT INTO d.PUBLIC.x VALUES (1)", writer);
        shared.execute("INSERT INTO d.PUBLIC.y VALUES (1)", writer);
        final TableStorage x = shared.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.X");
        final TableStorage y = shared.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.Y");
        final int pointsOfX = x.getSnapshots().size();
        final int pointsOfY = y.getSnapshots().size();
        shared.execute("BEGIN", writer);
        shared.execute("INSERT INTO d.PUBLIC.x VALUES (2)", writer);
        shared.execute("UPDATE d.PUBLIC.y SET i = 5", writer);
        failTheCommit(shared.getEngine());
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                shared.execute("COMMIT", writer);
            }
        });
        // The same thread serves another session's query, as a request thread of a server does.
        assertEquals("1", String.valueOf(shared.executeQuery("SELECT SUM(i) FROM d.PUBLIC.x", reader).getRows()
            .get(0).getValue(0)));
        assertEquals(pointsOfX, x.getSnapshots().size(), "no point is added to a table the commit took back");
        assertEquals(pointsOfY, y.getSnapshots().size(), "no point is added to a table the commit took back");
        // The table's next change is a point as ever.
        shared.execute("INSERT INTO d.PUBLIC.x VALUES (3)", reader);
        assertEquals(pointsOfX + 1, x.getSnapshots().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theNextStatementSnapshotsNothingAfterAFailedAutocommit(final boolean parallelWrites) {
        alone = new DatabaseEngine(config(parallelWrites, true));
        alone.execute("CREATE DATABASE d");
        alone.execute("CREATE TABLE d.PUBLIC.x (i INT)");
        alone.execute("INSERT INTO d.PUBLIC.x VALUES (1)");
        alone.execute("""
            CREATE FUNCTION d.PUBLIC.fails_at_the_end() RETURNS INT LANGUAGE JAVA HANDLER = 'F.f' AS $$
            class F {
                public static int f() {
                    return dev.frostlake.transaction.SnapshotDueAfterFailureTest.failTheCommitOfTheStatement();
                }
            }
            $$""");
        final TableStorage x = alone.getStorageEngine().getTableStorage("D.PUBLIC.X");
        final int points = x.getSnapshots().size();
        hooked = alone;
        try {
            assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    alone.execute("INSERT INTO d.PUBLIC.x SELECT d.PUBLIC.fails_at_the_end()");
                }
            });
        } finally {
            hooked = null;
        }
        assertEquals(1L, alone.executeQuery("SELECT * FROM d.PUBLIC.x").getRowCount());
        assertEquals(points, x.getSnapshots().size(), "no point is added to a table the commit took back");
    }

    /** Called by a function inside a statement: the statement's own commit fails once its rows are written. */
    public static int failTheCommitOfTheStatement() {
        failTheCommit(hooked);
        return 2;
    }

    @Test
    public void theNextStatementSnapshotsNothingAfterAStatementThatWroteAtOnceFailed() {
        alone = new DatabaseEngine(config(false, false));
        alone.execute("CREATE DATABASE d");
        alone.execute("CREATE TABLE d.PUBLIC.x (i INT NOT NULL)");
        alone.execute("INSERT INTO d.PUBLIC.x VALUES (1)");
        final TableStorage x = alone.getStorageEngine().getTableStorage("D.PUBLIC.X");
        final int points = x.getSnapshots().size();
        final long writes = x.writeCount();
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                alone.execute("""
                    INSERT INTO d.PUBLIC.x
                    SELECT IFF(SEQ4() < 2, 7, NULL) FROM TABLE(GENERATOR(ROWCOUNT => 3))""");
            }
        });
        assertTrue(x.writeCount() > writes, "the statement wrote rows before it failed");
        // The failed statement settles what its undo left due, holding what it held: the rows as they stood.
        final int settled = x.getSnapshots().size();
        for (int i = points; i < settled; i++) {
            assertEquals(1, x.getSnapshots().get(i).rows.size(), "no point holds the rows taken back");
        }
        assertEquals(1L, alone.executeQuery("SELECT * FROM d.PUBLIC.x").getRowCount());
        assertEquals(settled, x.getSnapshots().size(), "the next statement takes no snapshot of the table");
    }

    @Test
    public void aFailedStatementInsideATransactionThatWritesAtOnceLeavesItsTableToTheCommit() {
        alone = new DatabaseEngine(config(false, false));
        alone.execute("CREATE DATABASE d");
        alone.execute("CREATE TABLE d.PUBLIC.x (i INT NOT NULL)");
        alone.execute("INSERT INTO d.PUBLIC.x VALUES (1)");
        final TableStorage x = alone.getStorageEngine().getTableStorage("D.PUBLIC.X");
        final int points = x.getSnapshots().size();
        alone.execute("BEGIN");
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                alone.execute("""
                    INSERT INTO d.PUBLIC.x
                    SELECT IFF(SEQ4() < 2, 7, NULL) FROM TABLE(GENERATOR(ROWCOUNT => 3))""");
            }
        });
        alone.executeQuery("SELECT * FROM d.PUBLIC.x");
        assertEquals(points, x.getSnapshots().size(), "no point is taken while the transaction is open");
        alone.execute("INSERT INTO d.PUBLIC.x VALUES (2)");
        alone.execute("COMMIT");
        assertEquals(2, x.getSnapshots().get(x.getSnapshots().size() - 1).rows.size(),
            "the commit's point holds the committed rows");
    }
}
