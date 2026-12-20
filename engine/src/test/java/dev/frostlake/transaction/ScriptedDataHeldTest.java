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
import dev.frostlake.metastore.StatementSession;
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
 * What a request that runs a block beside other sessions' requests takes for the statements that change rows and
 * streams' records and no object of the catalog other sessions reach: a DML statement of an open transaction that
 * is not computed beside others, the COMMIT of a transaction that holds rows, streams and a load history to forget,
 * and a CREATE TEMPORARY TABLE … AS SELECT over a stream hold the engine's data alone and share the engine.
 */
public class ScriptedDataHeldTest {

    private DatabaseEngine engine;

    /** What the request asked of its holds, in order. */
    private final List<String> asked = new ArrayList<String>();

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE t (k INT, v INT)");
        engine.execute("CREATE TABLE u (k INT, v INT)");
        engine.execute("CREATE STREAM st ON TABLE t");
        engine.execute("CREATE VIEW tv AS SELECT k, v FROM t WHERE k > 0");
        engine.execute("CREATE STREAM sv ON VIEW tv");
        engine.execute("INSERT INTO t VALUES (1, 10), (2, 20)");
        StatementSession.bind(Long.valueOf(7));
        asked.clear();
    }

    @AfterEach
    public void tearDown() {
        ScriptedRequest.end();
        StatementSession.unbind();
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

    private long number(final String sql) {
        return ((Number) engine.execute(sql).getResultSets().get(0).getRows().get(0).getValues().get(0)).longValue();
    }

    private int count(final String what) {
        int count = 0;
        for (final String each : asked) {
            if (each.equals(what)) {
                count++;
            }
        }
        return count;
    }

    @Test
    public void aTransactionOverAStreamIsReadAndEndedHoldingTheData() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              c INT;
            BEGIN
              BEGIN TRANSACTION;
              INSERT INTO u SELECT k, v FROM sv;
              COMMIT;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        assertEquals(1, count("sharing"), "the INSERT held its database, sharing the data: " + asked);
        assertEquals(1, count("apply"), "the COMMIT held the data alone: " + asked);
        assertFalse(asked.contains("alone"), "neither took the engine alone: " + asked);
        ScriptedRequest.end();
        assertEquals(0L, number("SELECT COUNT(*) FROM sv"), "the COMMIT moved the view's stream on");
    }

    @Test
    public void aTransactionsStatementNamedThroughAVariableHoldsTheData() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              target VARCHAR DEFAULT 'u';
              c INT;
            BEGIN
              BEGIN TRANSACTION;
              INSERT INTO IDENTIFIER(:target) SELECT k, v FROM t;
              COMMIT;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        assertTrue(asked.contains("apply"), asked.toString());
        assertFalse(asked.contains("alone"), asked.toString());
    }

    @Test
    public void aTransactionThatOverwroteATableIsEndedHoldingTheData() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              c INT;
            BEGIN
              BEGIN TRANSACTION;
              INSERT OVERWRITE INTO u SELECT k, v FROM t;
              COMMIT;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        assertFalse(asked.contains("alone"), "the COMMIT forgot the table's load history holding the data: " + asked);
    }

    @Test
    public void aTransactionsInsertFromAQueryTextHoldsTheData() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              source VARCHAR DEFAULT 'SELECT k, v FROM t';
              c INT;
            BEGIN
              BEGIN TRANSACTION;
              INSERT INTO u SELECT k, v FROM TABLE(TO_QUERY(:source));
              COMMIT;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        assertTrue(asked.contains("apply"), asked.toString());
        assertFalse(asked.contains("alone"), "the text is a query: " + asked);
    }

    @Test
    public void anInsertFromATextThatCallsAProcedureRunsAgainAloneAndOnce() {
        engine.execute("CREATE TABLE made (n INT)");
        engine.execute("""
            CREATE PROCEDURE noted() RETURNS TABLE (k INT, v INT) LANGUAGE SQL AS
            $$
            DECLARE
              r RESULTSET;
            BEGIN
              INSERT INTO made VALUES (1);
              r := (SELECT k, v FROM t);
              RETURN TABLE(r);
            END
            $$""");
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              source VARCHAR DEFAULT 'CALL noted()';
              c INT;
            BEGIN
              BEGIN TRANSACTION;
              INSERT INTO u SELECT k, v FROM TABLE(TO_QUERY(:source));
              COMMIT;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        final int held = asked.indexOf("sharing");
        assertTrue(held >= 0, "it began holding its database: " + asked);
        assertTrue(asked.subList(held, asked.size()).contains("alone"),
            "and ran again holding the engine, where its text calls a procedure: " + asked);
        ScriptedRequest.end();
        assertEquals(1L, number("SELECT COUNT(*) FROM made"), "the procedure ran once");
    }

    @Test
    public void anInsertFromAQueryTextHoldsTheDataWhereEachStatementCommits() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              c INT;
            BEGIN
              INSERT INTO u SELECT k, v FROM TABLE(TO_QUERY('SELECT k, v FROM t'));
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        assertTrue(asked.contains("apply"), asked.toString());
        assertFalse(asked.contains("alone"), asked.toString());
    }

    @Test
    public void anInsertFromATextThatRunsAnotherTextRunsAgainAlone() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              c INT;
            BEGIN
              INSERT INTO u SELECT k, v FROM TABLE(TO_QUERY('SELECT k, v FROM TABLE(TO_QUERY(''SELECT k, v FROM t''))'));
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        final int held = asked.indexOf("sharing");
        assertTrue(held >= 0 && asked.subList(held, asked.size()).contains("alone"), asked.toString());
        ScriptedRequest.end();
        assertEquals(2L, number("SELECT COUNT(*) FROM u"), "its rows were stored once");
    }

    @Test
    public void asyncJobsAreJudgedAsTheyRun() {
        ScriptedRequest.begin(locks());
        assertEquals(3L, number("""
            DECLARE
              c INT;
            BEGIN
              ASYNC (INSERT INTO u SELECT k, v FROM t);
              ASYNC (INSERT INTO u VALUES (9, 90));
              AWAIT ALL;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        assertFalse(asked.contains("alone"), "neither the ASYNC nor the AWAIT took the engine: " + asked);
    }

    @Test
    public void aTableAlteredOrDroppedInItsDatabaseSharesTheEngine() {
        ScriptedRequest.begin(locks());
        engine.execute("""
            BEGIN
              ALTER TABLE u ADD COLUMN w INT;
              BEGIN TRANSACTION;
              INSERT INTO t VALUES (3, 30);
              DROP TABLE u;
            END""");
        assertEquals(2, count("aloneInDatabase"), asked.toString());
        assertFalse(asked.contains("alone"), asked.toString());
        ScriptedRequest.end();
        assertEquals(3L, number("SELECT COUNT(*) FROM t"), "the DROP committed the transaction it stood in");
    }

    @Test
    public void aTemporaryTableMadeFromAStreamIsMadeHoldingTheData() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              c INT;
            BEGIN
              CREATE TEMPORARY TABLE c1 AS SELECT k, v FROM st;
              SELECT COUNT(*) INTO :c FROM c1;
              RETURN c;
            END"""));
        final int held = asked.indexOf("apply");
        assertTrue(held >= 0, asked.toString());
        assertTrue(asked.indexOf("publish") > held, "the table was stored while the data was held: " + asked);
        assertFalse(asked.contains("alone"), asked.toString());
        assertTrue(asked.subList(held, asked.size()).contains("rest"), "and the data was let go after: " + asked);
        ScriptedRequest.end();
        assertEquals(0L, number("SELECT COUNT(*) FROM st"), "the statement moved the stream on");
    }

    @Test
    public void aSharedTableMadeFromAStreamIsMadeHoldingItsDatabase() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              c INT;
            BEGIN
              CREATE TABLE c2 AS SELECT k, v FROM st;
              SELECT COUNT(*) INTO :c FROM c2;
              RETURN c;
            END"""));
        assertTrue(asked.contains("aloneInDatabase"), asked.toString());
        assertFalse(asked.contains("alone"), asked.toString());
        ScriptedRequest.end();
        assertEquals(0L, number("SELECT COUNT(*) FROM st"), "the statement moved the stream on");
    }

    @Test
    public void aTableMadeOrClonedInsideATransactionIsMadeHoldingItsDatabase() {
        ScriptedRequest.begin(locks());
        assertEquals(4L, number("""
            DECLARE
              c INT;
            BEGIN
              BEGIN TRANSACTION;
              INSERT INTO u VALUES (7, 70);
              CREATE OR REPLACE TABLE c3 AS SELECT k, v FROM t;
              CREATE TABLE c4 CLONE t;
              SELECT (SELECT COUNT(*) FROM c3) + (SELECT COUNT(*) FROM c4) INTO :c;
              RETURN c;
            END"""));
        assertEquals(2, count("aloneInDatabase"), asked.toString());
        assertFalse(asked.contains("alone"), asked.toString());
        ScriptedRequest.end();
        assertEquals(1L, number("SELECT COUNT(*) FROM u"), "the first of them committed the transaction");
    }

    @Test
    public void aStatementNamedThroughAVariableHoldsTheDataWhereEachStatementCommits() {
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              target VARCHAR DEFAULT 'u';
              c INT;
            BEGIN
              INSERT INTO IDENTIFIER(:target) SELECT k, v FROM t;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        assertTrue(asked.contains("apply"), asked.toString());
        assertFalse(asked.contains("alone"), asked.toString());
    }

    @Test
    public void aQueryThatDrawsFromASequenceHoldsTheData() {
        engine.execute("CREATE SEQUENCE numbers");
        ScriptedRequest.begin(locks());
        assertEquals(3L, number("""
            DECLARE
              a INT;
              b INT;
            BEGIN
              SELECT numbers.NEXTVAL INTO :a;
              SELECT numbers.NEXTVAL INTO :b;
              RETURN a + b;
            END"""));
        assertTrue(asked.contains("apply"), asked.toString());
        assertFalse(asked.contains("alone"), asked.toString());
    }

    @Test
    public void aCallInsideATransactionThatReadsAStreamCarriesItsStatements() {
        engine.execute("""
            CREATE PROCEDURE moved() RETURNS INT LANGUAGE SQL AS
            $$
            BEGIN
              INSERT INTO u SELECT k, v FROM st;
              RETURN 1;
            END
            $$""");
        ScriptedRequest.begin(locks());
        assertEquals(2L, number("""
            DECLARE
              r INT;
              c INT;
            BEGIN
              BEGIN TRANSACTION;
              r := (CALL moved());
              COMMIT;
              SELECT COUNT(*) INTO :c FROM u;
              RETURN c;
            END"""));
        assertFalse(asked.contains("alone"), "the CALL reads nothing itself: " + asked);
    }
}
