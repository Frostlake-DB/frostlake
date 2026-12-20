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
import dev.frostlake.storage.RowsLocked;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request that runs a block beside other sessions' requests rests between two statements, holding none of the
 * engine's data: an expression that works on values alone is worked out resting, one that may read the engine's
 * state holds the data while it is evaluated, and rows read outside any statement are read holding it.
 */
public class ScriptedRestTest {

    private DatabaseEngine engine;

    /** What the request asked of its holds, in order. */
    private final List<String> asked = new ArrayList<String>();

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE t (k INT, v INT)");
        engine.execute("INSERT INTO t VALUES (1, 10), (2, 20)");
        asked.clear();
    }

    @AfterEach
    public void tearDown() {
        ScriptedRequest.end();
        engine.shutdown();
    }

    /** Holds that take nothing and note what was asked of them. */
    private ScriptedLocks locks() {
        return new ScriptedLocks() {
            private boolean alone;
            private boolean local;
            private boolean resting;

            @Override
            public void read() {
                alone = false;
                local = false;
                resting = false;
                asked.add("read");
            }

            @Override
            public void rest() {
                alone = false;
                local = false;
                resting = true;
                asked.add("rest");
            }

            @Override
            public void readsRows() {
                if (resting) {
                    // As the engine's holds do: only a request that rests comes to hold the data here.
                    resting = false;
                    asked.add("readsRows");
                }
            }

            @Override
            public void compute() {
                alone = false;
                local = false;
                resting = false;
                asked.add("compute");
            }

            @Override
            public void applyOver(final RowsToHold rows, final Set<RowsLocked> read) {
                apply();
            }

            @Override
            public void apply() {
                resting = false;
                asked.add("apply");
            }

            @Override
            public void holdDataShared() {
                // Nothing to take.
            }

            @Override
            public void releaseDataShared() {
                // Nothing was taken.
            }

            @Override
            public void publish() {
                asked.add("publish");
            }

            @Override
            public boolean park() {
                return false;
            }

            @Override
            public void unpark() {
                // Never parked.
            }

            @Override
            public void alone() {
                alone = true;
                resting = false;
                asked.add("alone");
            }

            @Override
            public void aloneInDatabase(final String database) {
                local = true;
                asked.add("aloneInDatabase");
            }

            @Override
            public void aloneInDatabaseSharingData(final String database) {
                local = true;
                resting = false;
                asked.add("sharing");
            }

            @Override
            public boolean sharesDataInDatabase() {
                return false;
            }

            @Override
            public boolean takeRefusal() {
                return false;
            }

            @Override
            public void keepRefusal() {
            }

            @Override
            public void publishInDatabase(final String database) {
                publish();
            }

            @Override
            public void aloneOverRows() {
                alone = true;
                resting = false;
                asked.add("alone");
            }

            @Override
            public void catalogChanged() {
                // Nothing is read of a catalog here.
            }

            @Override
            public boolean holdsDataAlone() {
                return alone || local;
            }

            @Override
            public boolean isAlone() {
                return alone;
            }

            @Override
            public void yieldToWaiting() {
                // Nobody waits.
            }

            @Override
            public void release() {
                alone = false;
                local = false;
            }
        };
    }

    private Object answer(final String block) {
        return engine.execute(block).getResultSets().get(0).getRows().get(0).getValues().get(0);
    }

    @Test
    public void expressionsOverValuesAreWorkedOutResting() {
        ScriptedRequest.begin(locks());
        final Object answered = answer("""
            DECLARE
              n INT DEFAULT 1;
              s VARCHAR;
            BEGIN
              n := n + 1;
              s := UPPER('a') || n;
              IF (LENGTH(s) = 2) THEN
                s := s || '!';
              END IF;
              RETURN s;
            END""");
        assertEquals("A2!", answered);
        assertTrue(asked.contains("rest"), asked.toString());
        assertFalse(asked.contains("read"), asked.toString());
        assertFalse(asked.contains("readsRows"), asked.toString());
        assertFalse(asked.contains("alone"), asked.toString());
    }

    @Test
    public void anExpressionThatMayReadTheEnginesStateHoldsTheData() {
        ScriptedRequest.begin(locks());
        final Object answered = answer("""
            DECLARE
              s VARCHAR;
            BEGIN
              s := CASE WHEN CURRENT_SCHEMA() = 'PUBLIC' THEN CURRENT_DATABASE() || '.PUBLIC' ELSE 'none' END;
              RETURN s;
            END""");
        assertEquals("D.PUBLIC", answered);
        final int read = asked.indexOf("read");
        assertTrue(read >= 0, asked.toString());
        assertTrue(asked.lastIndexOf("rest") > read, "it rests again once the value is worked out: " + asked);
    }

    @Test
    public void aStatementThatHoldsTheDataRestsAsItEnds() {
        ScriptedRequest.begin(locks());
        final Object answered = answer("""
            DECLARE
              c INT;
            BEGIN
              SELECT COUNT(*) INTO :c FROM t;
              INSERT INTO t VALUES (3, 30);
              SELECT COUNT(*) INTO :c FROM t;
              RETURN c;
            END""");
        assertEquals(3L, ((Number) answered).longValue());
        assertEquals("rest", asked.get(asked.size() - 1), asked.toString());
        assertFalse(asked.contains("readsRows"), "its statements took what they read themselves: " + asked);
    }

    @Test
    public void rowsReadBetweenTwoStatementsAreReadHoldingTheData() {
        ScriptedRequest.begin(locks());
        final ScriptedStep block = ScriptedRequest.enter(ScriptedStep.CARRIES);
        assertEquals("rest", asked.get(asked.size() - 1), asked.toString());
        assertEquals(2, engine.getStorageEngine().getTableStorage("D.PUBLIC.T").scan().size());
        assertEquals("readsRows", asked.get(asked.size() - 1), asked.toString());
        ScriptedRequest.betweenStatements();
        assertEquals("rest", asked.get(asked.size() - 1), "the block's next statement finds it resting: " + asked);
        ScriptedRequest.leave(block, true);
    }

    @Test
    public void aStatementThatHoldsTheDataKeepsItToItsCommit() {
        engine.execute("CREATE TABLE u (k INT, v INT)");
        engine.execute("CREATE VIEW tv AS SELECT k, v FROM t WHERE k > 0");
        engine.execute("ALTER TABLE t SET CHANGE_TRACKING = TRUE");
        engine.execute("CREATE STREAM sv ON VIEW tv");
        engine.execute("INSERT INTO t VALUES (7, 70)");
        asked.clear();
        ScriptedRequest.begin(locks());
        final Object answered = answer("""
            DECLARE
              c INT;
            BEGIN
              INSERT INTO u SELECT k, v FROM sv;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END""");
        assertEquals(1L, ((Number) answered).longValue());
        final int held = asked.indexOf("sharing");
        assertTrue(held >= 0, "the statement over the view's stream held its database: " + asked);
        assertFalse(asked.contains("alone"), asked.toString());
        // Its rows are applied and its stream moved on as it commits, after it has ended: nothing of that is read
        // or written by a request that rests.
        assertFalse(asked.contains("readsRows"), "the commit ran holding the data: " + asked);
        assertTrue(asked.subList(held, asked.size()).contains("rest"), "and let it go afterwards: " + asked);
    }
}
