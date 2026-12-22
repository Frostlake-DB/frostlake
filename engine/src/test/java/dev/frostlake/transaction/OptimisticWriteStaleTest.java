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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.metastore.CounterDraw;
import dev.frostlake.metastore.StatementDraws;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DML statement whose table was written between its computation and the moment it holds the data alone: what it
 * computed is dropped and it runs again over what the table holds then, once, as one statement. The write of another
 * session is played here by the gate itself, which stores a row as it takes the data.
 */
public class OptimisticWriteStaleTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE t (k INT, v INT)");
        engine.execute("INSERT INTO t VALUES (1, 10), (2, 20)");
    }

    @AfterEach
    public void tearDown() {
        OptimisticWrite.end();
        engine.shutdown();
    }

    /** A gate that stores a row of (3, 30) in the table as the statement takes the data, or stores none. */
    private OptimisticWriteGate gate(final boolean writes) {
        return new OptimisticWriteGate() {
            private boolean exclusive;

            @Override
            public void holdDataShared() {
                // No other session runs beside this test's statements.
            }

            @Override
            public void releaseDataShared() {
                // Nothing was taken.
            }

            @Override
            public void takeExclusiveOver(final RowsToHold rows, final Set<RowsLocked> read) {
                takeExclusive();
            }

            @Override
            public void takeExclusive() {
                final boolean first = !exclusive;
                exclusive = true;
                if (writes && first) {
                    final TableStorage storage = engine.getStorageEngine().getTableStorage("D.PUBLIC.T");
                    storage.insert(new Row(Long.valueOf(3), Long.valueOf(30)));
                }
            }

            @Override
            public boolean isExclusive() {
                return exclusive;
            }
        };
    }

    private long number(final String sql) {
        return ((Number) engine.executeQuery(sql).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void anUntouchedTableKeepsWhatTheStatementComputed() {
        final OptimisticWriteGate gate = gate(false);
        OptimisticWrite.begin(gate);
        engine.execute("UPDATE t SET v = v + 1");
        OptimisticWrite.end();
        assertTrue(gate.isExclusive(), "the statement took the data before it committed");
        assertEquals(32L, number("SELECT SUM(v) FROM t"));
    }

    @Test
    public void aTableWrittenMeanwhileIsComputedAgain() {
        OptimisticWrite.begin(gate(true));
        final long updated = ((Number) engine.execute("UPDATE t SET v = v + 1").getResultSets().get(0)
            .getRows().get(0).getValues().get(0)).longValue();
        OptimisticWrite.end();
        assertEquals(3L, updated, "the statement ran again over the row stored meanwhile");
        assertEquals(63L, number("SELECT SUM(v) FROM t"), "each row was updated once");
    }

    @Test
    public void anInsertFromATableWrittenMeanwhileReadsItAgain() {
        engine.execute("CREATE TABLE copy (k INT, v INT)");
        OptimisticWrite.begin(gate(true));
        engine.execute("INSERT INTO copy SELECT k, v FROM t");
        OptimisticWrite.end();
        assertEquals(3L, number("SELECT COUNT(*) FROM copy"), "the rows computed first were dropped, not added to");
    }

    @Test
    public void aFailureOverRowsThatMovedIsJudgedAgain() {
        // The division fails over the two rows the statement read first, and again over the three it reads alone.
        OptimisticWrite.begin(gate(true));
        assertEquals("DML operation to table T failed on column V with error: Division by zero",
            assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.execute("UPDATE t SET v = v / (k - k)");
                }
            }).getMessage());
        OptimisticWrite.end();
        assertEquals(60L, number("SELECT SUM(v) FROM t"), "the failed statement changed no row");
    }

    @Test
    public void aFailureOverRowsThatStoodIsTheStatements() {
        final OptimisticWriteGate gate = gate(false);
        OptimisticWrite.begin(gate);
        assertEquals("DML operation to table T failed on column V with error: Division by zero",
            assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.execute("UPDATE t SET v = v / (k - k)");
                }
            }).getMessage());
        OptimisticWrite.end();
        assertTrue(gate.isExclusive(), "the failure was undone holding the data");
        assertEquals(30L, number("SELECT SUM(v) FROM t"));
    }

    @Test
    public void anInsertThatReadsNothingOfItsTargetIsNotComputedAgain() {
        final long staleBefore = OptimisticWrite.staleCount();
        // The gate stores (3, 30) in t as each statement takes the data: another session's INSERT, in effect.
        OptimisticWrite.begin(gate(true));
        engine.execute("INSERT INTO t VALUES (4, 40)");
        OptimisticWrite.end();
        engine.execute("CREATE TABLE src (k INT, v INT)");
        engine.execute("INSERT INTO src VALUES (5, 50)");
        OptimisticWrite.begin(gate(true));
        engine.execute("INSERT INTO t SELECT k, v FROM src");
        OptimisticWrite.end();
        assertEquals(staleBefore, OptimisticWrite.staleCount(), "neither INSERT read a row of its target");
        assertEquals(6L, number("SELECT COUNT(*) FROM t"));
        assertEquals(180L, number("SELECT SUM(v) FROM t"));
    }

    @Test
    public void aStatementRunAgainDrawsAfresh() {
        engine.execute("CREATE SEQUENCE sq");
        engine.execute("CREATE TABLE drawn (n INT, k INT)");
        // Reading t makes the INSERT stale: the gate stores a row in t as the statement takes the data.
        OptimisticWrite.begin(gate(true));
        engine.execute("INSERT INTO drawn SELECT sq.NEXTVAL, k FROM t");
        OptimisticWrite.end();
        assertEquals(3L, number("SELECT COUNT(*) FROM drawn"), "the statement ran again over the three rows");
        assertEquals(3L, number("SELECT COUNT(DISTINCT n) FROM drawn"));
        assertEquals(3L, number("SELECT MIN(n) FROM drawn"), "the two values the dropped rows drew are a gap");
    }

    @Test
    public void theDrawsOfADroppedComputationLeaveTheRecord() {
        StatementDraws.beginRecording();
        StatementDraws.record("SEQUENCE:S", 1L);
        final int kept = StatementDraws.drawnSoFar();
        StatementDraws.record("SEQUENCE:S", 2L);
        StatementDraws.record("SEQUENCE:S", 3L);
        StatementDraws.dropAfter(kept);
        StatementDraws.record("SEQUENCE:S", 4L);
        final List<CounterDraw> draws = StatementDraws.endRecording();
        assertEquals(2, draws.size());
        assertEquals(1L, draws.get(0).getValue());
        assertEquals(4L, draws.get(1).getValue());
        assertEquals(-1, StatementDraws.drawnSoFar(), "nothing is being recorded");
    }
}
