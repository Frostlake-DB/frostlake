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

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Two engines in one process number their transactions alike, each from one. A transaction a thread began on one
 * engine through the engine itself stays that thread's, whatever a connection to the other engine held under the same
 * number: a connection without a transaction clears only a binding another connection of its own engine left.
 */
public class TwoEnginesConnectionTransactionTest {

    private DatabaseEngine first;
    private DatabaseEngine second;

    @BeforeEach
    public void setUp() {
        first = prepared();
        second = prepared();
    }

    @AfterEach
    public void tearDown() {
        first.shutdown();
        second.shutdown();
    }

    private static DatabaseEngine prepared() {
        final DatabaseEngine engine = new DatabaseEngine();
        assertTrue(engine.execute("CREATE DATABASE d").isSuccess());
        assertTrue(engine.execute("USE SCHEMA d.PUBLIC").isSuccess());
        assertTrue(engine.execute("CREATE TABLE t (v INT)").isSuccess());
        return engine;
    }

    private static long count(final Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    @Test
    public void aConnectionToOneEngineLeavesTheOtherEnginesTransactionOfTheSameNumberBound() throws SQLException {
        try (DirectConnection toFirst = new DirectConnection(first);
             Statement onFirst = toFirst.createStatement()) {
            // A connection to the first engine holds a transaction, and this thread began one on the second engine
            // itself: the two are brought to the same number.
            onFirst.execute("BEGIN");
            assertTrue(second.execute("BEGIN").isSuccess());
            Long held = first.getTransactionManager().getCurrentTransactionId();
            Long own = second.getTransactionManager().getCurrentTransactionId();
            assertNotNull(held);
            assertNotNull(own);
            for (int step = 0; step < 1000 && !held.equals(own); step++) {
                if (held.longValue() < own.longValue()) {
                    onFirst.execute("ROLLBACK");
                    onFirst.execute("BEGIN");
                    held = first.getTransactionManager().getCurrentTransactionId();
                } else {
                    assertTrue(second.execute("ROLLBACK").isSuccess());
                    assertTrue(second.execute("BEGIN").isSuccess());
                    own = second.getTransactionManager().getCurrentTransactionId();
                }
            }
            if (!held.equals(own)) {
                fail("The two engines' transactions never came to one number: " + held + " and " + own);
            }
            assertTrue(second.execute("INSERT INTO d.PUBLIC.t VALUES (1)").isSuccess());

            // A connection to the second engine, which holds no transaction, runs on this thread: the thread's own
            // transaction stays bound, so the statement reads what the transaction wrote.
            try (DirectConnection toSecond = new DirectConnection(second);
                 Statement onSecond = toSecond.createStatement()) {
                assertEquals(1L, count(onSecond), "the row the thread's open transaction wrote");
                assertEquals(own, second.getTransactionManager().getCurrentTransactionId(),
                    "the transaction the thread began on the second engine is still its own");
                assertTrue(second.execute("COMMIT").isSuccess(), "the thread commits its transaction");
                assertNull(second.getTransactionManager().getCurrentTransactionId());
                assertEquals(1L, count(onSecond), "the committed row");
            }
            assertTrue(second.getTransactionManager().getActiveTransactions().isEmpty(),
                "no transaction is left open on the second engine");
            onFirst.execute("ROLLBACK");
        }
    }

    @Test
    public void aConnectionWithoutATransactionDoesNotRunInAnotherConnectionsOfItsEngine() throws SQLException {
        try (DirectConnection writing = new DirectConnection(first);
             Statement writes = writing.createStatement();
             DirectConnection reading = new DirectConnection(first);
             Statement reads = reading.createStatement()) {
            writes.execute("BEGIN");
            writes.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
            // The writing connection's transaction is left bound to this thread: the reading one clears it.
            assertEquals(0L, count(reads), "another connection's uncommitted row is not read");
            assertEquals(1L, count(writes), "the connection reads its own uncommitted row");
            writes.execute("COMMIT");
            assertEquals(1L, count(reads));
            // A binding to the ended transaction, left on the thread, is no transaction for the other connection.
            reads.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
            assertEquals(2L, count(writes), "the other connection's statement committed at its end");
        }
        assertTrue(first.getTransactionManager().getActiveTransactions().isEmpty());
    }
}
