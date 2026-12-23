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
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExclusiveEngineLock;
import dev.frostlake.ExecutionResult;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Where a statement that reads rows sleeps its SYSTEM$WAIT calls, and through what. The request of this thread
 * gives the engine up through a release that records each step, and another session's statement runs to its end
 * the first time the release pauses, so the order is the test's own: the statement has read every row before the
 * engine is given up - its answer is of the table as it stood - the engine is given up once, and the statement
 * that follows reads what the other session wrote meanwhile. A statement that fails does not sleep, and a wait
 * inside a statement that changes anything never goes through the release: it keeps the engine.
 */
public class WaitsSleptThroughTheRequestsReleaseTest {

    private DatabaseEngine engine;

    /** What the request's release was asked to do, in order; a pause is noted once. */
    private final List<String> steps = new ArrayList<String>();

    /** What another session runs the first time the release pauses, or null. */
    private String gapStatement;
    private final AtomicReference<String> gapOutcome = new AtomicReference<String>();

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        // The test's release decides what runs at once, as a wrapper's holds do.
        engine.setExclusiveLock(new ExclusiveEngineLock() {
            @Override
            public boolean acquire() {
                return false;
            }

            @Override
            public void release() {
                // Nothing was taken.
            }

            @Override
            public boolean acquireShared() {
                return false;
            }

            @Override
            public void releaseShared() {
                // Nothing was taken.
            }

            @Override
            public boolean keepsStill() {
                return true;
            }

            @Override
            public boolean guardsCallers() {
                return false;
            }
        });
        engine.execute("CREATE DATABASE w");
        engine.execute("USE w.PUBLIC");
        engine.execute("CREATE TABLE u (k INT)");
        engine.execute("INSERT INTO u VALUES (10)");
        TableLockGate.register(new EngineLockRelease() {
            @Override
            public void release() {
                steps.add("release");
            }

            @Override
            public void pause(final long millis) throws InterruptedException {
                if (!steps.contains("pause")) {
                    steps.add("pause");
                    inTheGap();
                }
                Thread.sleep(millis);
            }

            @Override
            public void reacquire() {
                steps.add("reacquire");
            }
        });
    }

    @AfterEach
    public void tearDown() {
        TableLockGate.unregister();
        engine.shutdown();
    }

    /** Runs the other session's statement, once, to its end. */
    private void inTheGap() {
        final String sql = gapStatement;
        if (sql == null) {
            return;
        }
        gapStatement = null;
        final Thread acting = new Thread(new Runnable() {
            @Override
            public void run() {
                gapOutcome.set(outcome(sql));
            }
        });
        acting.start();
        try {
            BoundedWait.join(acting);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** The rows of each result a request answers, {@code a|b ;; c} and {@code //} between two results. */
    private String outcome(final String sql) {
        try {
            final ExecutionResult result = engine.execute(sql);
            if (!result.isSuccess()) {
                return "REFUSED " + result.getErrorMessage();
            }
            final StringBuilder out = new StringBuilder();
            for (final ResultSet rows : result.getResultSets()) {
                out.append(out.length() == 0 ? "" : " // ");
                boolean first = true;
                for (final Row row : rows.getRows()) {
                    out.append(first ? "" : " ;; ");
                    first = false;
                    for (int i = 0; i < row.getValues().size(); i++) {
                        out.append(i == 0 ? "" : "|").append(row.getValues().get(i));
                    }
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** A request during whose first pause another session adds a row to the table. */
    private String withARowAddedInTheGap(final String sql) {
        gapStatement = "INSERT INTO w.PUBLIC.u VALUES (20)";
        gapOutcome.set(null);
        steps.clear();
        final String answered = outcome(sql);
        assertNull(gapStatement, "the request gave the engine up: " + answered);
        assertEquals("1", gapOutcome.get(), "the other session's INSERT ran while the request slept");
        return answered;
    }

    private static final List<String> ONCE = List.of("release", "pause", "reacquire");

    @Test
    public void aQueryOfABlockHasItsRowsBeforeItSleepsAndTheNextStatementReadsOn() {
        assertEquals("1 10 waited 1 milliseconds then 2", withARowAddedInTheGap("""
            DECLARE n INT; k INT; w VARCHAR; m INT;
            BEGIN
                SELECT COUNT(*), MAX(k), MAX(SYSTEM$WAIT(1, 'MILLISECONDS')) INTO :n, :k, :w FROM u;
                SELECT COUNT(*) INTO :m FROM u;
                RETURN n || ' ' || k || ' ' || w || ' then ' || m;
            END"""));
        assertEquals(ONCE, steps);
    }

    @Test
    public void aQueryAmongSeveralStatementsHasItsRowsBeforeItSleeps() {
        assertEquals("10|waited 1 milliseconds // 2", withARowAddedInTheGap(
            "SELECT k, SYSTEM$WAIT(1, 'MILLISECONDS') FROM u ORDER BY k; SELECT COUNT(*) FROM u"));
        assertEquals(ONCE, steps);
    }

    @Test
    public void aProceduresQueryHasItsRowsBeforeItSleeps() {
        engine.execute("""
            CREATE PROCEDURE counted_twice() RETURNS VARCHAR LANGUAGE SQL AS $$
            DECLARE n INT; m INT;
            BEGIN
                SELECT COUNT(*) INTO :n FROM u WHERE SYSTEM$WAIT(1, 'MILLISECONDS') IS NOT NULL;
                SELECT COUNT(*) INTO :m FROM u;
                RETURN n || ' then ' || m;
            END $$""");
        assertEquals("1 then 2", withARowAddedInTheGap("CALL counted_twice()"));
        assertEquals(ONCE, steps);
    }

    @Test
    public void aCursorHasItsRowsBeforeItSleeps() {
        assertEquals("10 waited 1 milliseconds then 2", withARowAddedInTheGap("""
            DECLARE c CURSOR FOR SELECT k, SYSTEM$WAIT(1, 'MILLISECONDS') FROM u ORDER BY k DESC;
                k INT; w VARCHAR; m INT;
            BEGIN
                OPEN c;
                SELECT COUNT(*) INTO :m FROM u;
                FETCH c INTO k, w;
                CLOSE c;
                RETURN k || ' ' || w || ' then ' || m;
            END"""));
        assertEquals(ONCE, steps);
    }

    @Test
    public void aBlocksExpressionHasItsValueBeforeItSleeps() {
        assertEquals("1 waited 1 milliseconds 1 then 2", withARowAddedInTheGap("""
            DECLARE m INT;
            BEGIN
                LET both VARCHAR := (SELECT COUNT(*) FROM u) || ' ' || SYSTEM$WAIT(1, 'MILLISECONDS') || ' '
                    || (SELECT COUNT(*) FROM u);
                SELECT COUNT(*) INTO :m FROM u;
                RETURN both || ' then ' || m;
            END"""));
        assertEquals(ONCE, steps);
        assertEquals("one state, then 3", withARowAddedInTheGap("""
            DECLARE m INT;
            BEGIN
                IF ((SELECT COUNT(*) FROM u) = 2 AND SYSTEM$WAIT(1, 'MILLISECONDS') IS NOT NULL
                        AND (SELECT COUNT(*) FROM u) = 2) THEN
                    SELECT COUNT(*) INTO :m FROM u;
                    RETURN 'one state, then ' || m;
                END IF;
                RETURN 'two states';
            END"""));
        assertEquals(ONCE, steps);
    }

    @Test
    public void aStatementThatFailsDoesNotSleep() {
        steps.clear();
        assertEquals("REFUSED Division by zero", outcome("SELECT SYSTEM$WAIT(30), 1 / (k - 10) FROM u"));
        assertEquals("caught Division by zero", outcome("""
            BEGIN
                SELECT SYSTEM$WAIT(30), 1 / (k - 10) FROM u;
                RETURN 'unreached';
            EXCEPTION WHEN OTHER THEN
                RETURN 'caught ' || SQLERRM;
            END"""));
        assertEquals(List.of(), steps);
    }

    @Test
    public void aWaitInsideAStatementThatChangesAnythingKeepsTheEngine() {
        steps.clear();
        assertEquals("1", outcome("INSERT INTO u SELECT k + 1 FROM u WHERE SYSTEM$WAIT(1, 'MILLISECONDS') IS NOT NULL"));
        assertEquals("2|0", outcome("UPDATE u SET k = k + LENGTH(SYSTEM$WAIT(1, 'MILLISECONDS')) - 21"));
        assertEquals("Table MADE successfully created.",
            outcome("CREATE TABLE made AS SELECT k, SYSTEM$WAIT(1, 'MILLISECONDS') AS w FROM u"));
        assertEquals("2", outcome("""
            BEGIN
                DELETE FROM u WHERE SYSTEM$WAIT(1, 'MILLISECONDS') IS NOT NULL;
                RETURN SQLROWCOUNT;
            END"""));
        assertEquals(List.of(), steps);
        assertEquals("10|waited 1 milliseconds ;; 11|waited 1 milliseconds", outcome("SELECT k, w FROM made ORDER BY k"));
    }
}
