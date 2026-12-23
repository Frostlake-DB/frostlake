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
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowsLocked;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A CREATE TABLE … AS SELECT whose query reads without holding the engine's data: where a table it read is written
 * while it reads, the statement creates nothing from those rows and runs again, alone. The write of another session
 * is played here by a function the query calls, which stores a row in the table the query has just read.
 */
public class ScriptedPublishTest {

    /** The engine the function writes to, and how many times it has been called. */
    private static DatabaseEngine target;
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static boolean writes;

    private DatabaseEngine engine;

    /** How many times the request took the engine alone, and its data alone to store a table of its session's. */
    private int alones;
    private int publishes;

    /** How many times it took one database alone, sharing the engine. */
    private int locals;

    /** What the query's function does: on its first call, stores (9, 90) in the table the query read. */
    public static int poke(final int value) {
        if (CALLS.getAndIncrement() == 0 && writes) {
            target.getStorageEngine().getTableStorage("D.PUBLIC.T").insert(new Row(Long.valueOf(9), Long.valueOf(90)));
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        target = engine;
        CALLS.set(0);
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE t (k INT, v INT)");
        engine.execute("INSERT INTO t VALUES (1, 10), (2, 20)");
        engine.execute("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { "
            + "public static int f(int x) { return dev.frostlake.transaction.ScriptedPublishTest.poke(x); } } $$");
    }

    @AfterEach
    public void tearDown() {
        ScriptedRequest.end();
        StatementSession.unbind();
        engine.shutdown();
    }

    /** Holds that take nothing: no other session runs beside this test's statements. */
    private ScriptedLocks locks() {
        return new ScriptedLocks() {
            private boolean alone;
            private boolean local;

            @Override
            public void read() {
                alone = false;
                local = false;
            }

            @Override
            public void compute() {
                alone = false;
                local = false;
            }

            @Override
            public void rest() {
                alone = false;
                local = false;
            }

            @Override
            public void readsRows() {
                // Nothing to take.
            }

            @Override
            public void applyOver(final RowsToHold rows, final Set<RowsLocked> read) {
                apply();
            }

            @Override
            public void apply() {
                // Nothing to take.
            }

            @Override
            public void aloneInDatabase(final String database) {
                local = true;
                locals++;
            }

            @Override
            public void aloneInDatabaseSharingData(final String database) {
                aloneInDatabase(database);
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
            public void catalogChanged() {
                // Nothing is read of a catalog here.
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
                publishes++;
            }

            @Override
            public void alone() {
                alone = true;
                alones++;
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
        return ((Number) engine.executeQuery(sql).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void rowsReadWhileTheTableStoodAreStored() {
        writes = false;
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TABLE c AS SELECT k, poke(v) v FROM t");
        ScriptedRequest.end();
        assertEquals(2L, number("SELECT COUNT(*) FROM c"));
        assertEquals(2, CALLS.get(), "the query ran once");
    }

    @Test
    public void aTableWrittenWhileTheQueryReadIsReadAgain() {
        writes = true;
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TABLE c AS SELECT k, poke(v) v FROM t");
        ScriptedRequest.end();
        assertEquals(3L, number("SELECT COUNT(*) FROM c"), "the table holds the rows the second reading found");
        assertEquals(120L, number("SELECT SUM(v) FROM c"));
        assertEquals(5, CALLS.get(), "two rows read first, three read again");
    }

    @Test
    public void aSessionsOwnTemporaryTableIsStoredSharingTheEngine() {
        writes = false;
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TEMPORARY TABLE c AS SELECT k, v FROM t");
        assertEquals(1, publishes);
        engine.execute("CREATE OR REPLACE TEMPORARY TABLE c AS SELECT k, v FROM t WHERE k = 1");
        ScriptedRequest.end();
        assertEquals(2, publishes);
        assertEquals(0, alones, "neither statement took the engine alone");
        assertEquals(1L, number("SELECT COUNT(*) FROM c"));
    }

    @Test
    public void aTemporaryTableReadFromMovedRowsIsReadAgainHoldingTheData() {
        writes = true;
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TEMPORARY TABLE c AS SELECT k, poke(v) v FROM t");
        ScriptedRequest.end();
        assertEquals(0, publishes);
        assertEquals(0, alones, "it stores its table holding its database, and shares the engine");
        assertEquals(1, locals);
        assertEquals(3L, number("SELECT COUNT(*) FROM c"));
    }

    @Test
    public void aTemporaryTableOverASharedTablesNameTakesItsDatabaseAlone() {
        writes = false;
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TEMPORARY TABLE t AS SELECT k, v FROM t WHERE k = 1");
        ScriptedRequest.end();
        assertEquals(0, publishes);
        assertEquals(0, alones, "it stores its table holding its database, and shares the engine");
        assertEquals(1, locals);
        assertEquals(1L, number("SELECT COUNT(*) FROM t"));
    }

    @Test
    public void aTemporaryTableAFutureGrantCoversTakesItsDatabaseAlone() {
        writes = false;
        engine.execute("CREATE ROLE reader");
        engine.execute("GRANT SELECT ON FUTURE TABLES IN SCHEMA d.PUBLIC TO ROLE reader");
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TEMPORARY TABLE c AS SELECT k, v FROM t");
        ScriptedRequest.end();
        assertEquals(0, publishes);
        assertEquals(0, alones, "it stores its table holding its database, and shares the engine");
        assertEquals(1, locals);
    }

    @Test
    public void aTemporaryTableWithWrittenColumnsTakesItsDatabaseAlone() {
        writes = false;
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TEMPORARY TABLE c (k INT, v INT) AS SELECT k, v FROM t");
        ScriptedRequest.end();
        assertEquals(0, publishes);
        assertEquals(0, alones, "it stores its table holding its database, and shares the engine");
        assertEquals(1, locals);
    }

    @Test
    public void aSessionsOwnTableOfPlainColumnsIsCreatedAndDroppedSharingTheEngine() {
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TEMPORARY TABLE c (k INT, name VARCHAR(20) NOT NULL)");
        assertEquals(1, publishes);
        engine.execute("INSERT INTO c VALUES (1, 'a')");
        engine.execute("CREATE OR REPLACE TEMPORARY TABLE c (k INT)");
        assertEquals(2, publishes);
        assertEquals(0L, number("SELECT COUNT(*) FROM c"));
        engine.execute("DROP TABLE c");
        ScriptedRequest.end();
        assertEquals(3, publishes);
        assertEquals(0, alones, "no statement took the engine alone");
    }

    @Test
    public void aTemporaryTableWithAColumnDefaultTakesItsDatabaseAlone() {
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("CREATE TEMPORARY TABLE c (k INT DEFAULT 1)");
        ScriptedRequest.end();
        assertEquals(0, publishes);
        assertEquals(0, alones, "it names no other database, and shares the engine");
        assertEquals(1, locals);
    }

    @Test
    public void droppingASharedTableTakesItsDatabaseAlone() {
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("DROP TABLE t");
        ScriptedRequest.end();
        assertEquals(0, publishes);
        assertEquals(0, alones, "the sessions of other databases do not wait for it");
        assertEquals(1, locals);
    }

    @Test
    public void droppingATableOfAnotherDatabaseTakesTheEngineAlone() {
        engine.execute("CREATE DATABASE other");
        engine.execute("CREATE TABLE other.public.o (k INT)");
        // Creating a database enters it: the session goes back to its own.
        engine.execute("USE d.PUBLIC");
        StatementSession.bind(Long.valueOf(7));
        ScriptedRequest.begin(locks());
        engine.execute("DROP TABLE other.public.o");
        ScriptedRequest.end();
        assertEquals(0, locals);
        assertEquals(1, alones);
    }

    @Test
    public void droppingATemporaryTableOverASharedOneTakesTheEngineAlone() {
        StatementSession.bind(Long.valueOf(7));
        engine.execute("CREATE TEMPORARY TABLE t (x INT)");
        ScriptedRequest.begin(locks());
        engine.execute("DROP TABLE t");
        ScriptedRequest.end();
        assertEquals(0, publishes);
        assertEquals(1, alones);
        assertEquals(2L, number("SELECT COUNT(*) FROM t"), "the shared table is uncovered");
    }
}
