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
import dev.frostlake.metastore.StatementSession;
import dev.frostlake.storage.RowsLocked;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A CREATE TABLE that judged where its table goes sharing its database lets the database go to take it alone
 * ({@code concurrency.parallelWrites}). A statement of another session that drops the database, makes it anew or
 * creates a table of the name in that moment is met by the CREATE TABLE as a statement begun after it would meet
 * it: nothing is stored under a schema no name reaches any more, and the name is free once the database stands
 * again. A DROP TABLE that judged its table the same way meets such a statement so too: it answered that the
 * table's storage was missing where the database was dropped under a session's own table. The other session's
 * statement runs here on a thread of its own, at the moment the statement takes its holds.
 */
public class TableStoredWhereItsNameStandsTest {

    /** What a statement that names the database answers once it is dropped. */
    private static final String GONE = "REFUSED SQL compilation error:\nDatabase 'D' does not exist or not "
        + "authorized. Your primary role SYSADMIN must have USAGE or any other privilege granted on DATABASE D.";

    /** What a DROP TABLE answers for a table that is not there, in a schema that is. */
    private static final String NO_TABLE = "REFUSED SQL compilation error:\nTable '<T>' does not exist or not "
        + "authorized. Your primary role SYSADMIN must have at least one privilege granted on TABLE <T>.";

    private static final AtomicInteger CALLS = new AtomicInteger();

    private DatabaseEngine engine;

    /** What another session runs when the statement next takes what it stores its table under, or null. */
    private String gapStatement;
    private final AtomicReference<String> gapOutcome = new AtomicReference<String>();

    /** How many times the request took the engine alone, its data alone, and one database alone. */
    private int alones;
    private int publishes;
    private int locals;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        // The test's holds decide what runs at once, as a wrapper's do: the other session's statement runs while the
        // statement of this thread is in the middle.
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
        engine.execute("CREATE DATABASE src");
        engine.execute("USE src.PUBLIC");
        engine.execute("CREATE TABLE t (k INT)");
        engine.execute("INSERT INTO t VALUES (1), (2)");
        engine.execute("CREATE DATABASE d");
    }

    @AfterEach
    public void tearDown() {
        ScriptedRequest.end();
        StatementSession.unbind();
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

    private String outcome(final String sql) {
        try {
            final ExecutionResult result = engine.execute(sql);
            return result.isSuccess() ? "OK" : "REFUSED " + result.getErrorMessage();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** A statement of a request that takes its holds as it goes, with another session's statement in the gap. */
    private String scripted(final String sql, final String inGap) {
        gapStatement = inGap;
        gapOutcome.set(null);
        ScriptedRequest.begin(locks());
        try {
            return outcome(sql);
        } finally {
            ScriptedRequest.end();
            assertNull(gapStatement, "the statement took what it stores its table under");
            assertEquals("OK", gapOutcome.get(), "the other session's statement ran in the gap");
        }
    }

    private long number(final String sql) {
        return ((Number) engine.executeQuery(sql).getRows().get(0).getValues().get(0)).longValue();
    }

    /**
     * Holds that take nothing but for the moment a statement takes what it stores its table under: there another
     * session's statement runs, as one that waited for the database would once the statement let go of it.
     */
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
                inTheGap();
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
                inTheGap();
                publishes++;
            }

            @Override
            public void alone() {
                inTheGap();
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

    @Test
    public void aTableFromAQueryIsNotStoredInADatabaseDroppedMeanwhile() {
        assertEquals(GONE,
            scripted("CREATE TABLE d.PUBLIC.c AS SELECT k FROM src.PUBLIC.t", "DROP DATABASE d"));

        assertFalse(engine.getStorageEngine().hasTable("D.PUBLIC.C"), "no rows are kept under the name");
        assertEquals("OK", outcome("CREATE DATABASE d"));
        assertEquals("OK", outcome("CREATE TABLE d.PUBLIC.c (k INT)"));
        assertEquals(0L, number("SELECT COUNT(*) FROM d.PUBLIC.c"));
    }

    @Test
    public void aTableFromAQueryIsStoredInTheDatabaseMadeAnewMeanwhile() {
        assertEquals("OK", scripted("CREATE TABLE d.PUBLIC.c AS SELECT k FROM src.PUBLIC.t",
            "CREATE OR REPLACE DATABASE d"));

        assertEquals(2L, number("SELECT COUNT(*) FROM d.PUBLIC.c"), "the database that stands holds the table");
        assertEquals(1L, number("SELECT COUNT(*) FROM d.INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'C'"));
        assertEquals("OK", outcome("CREATE OR REPLACE TABLE d.PUBLIC.c (k INT)"));
    }

    @Test
    public void aTableWithWrittenColumnsFollowsItsDatabaseTheSameWay() {
        assertEquals(GONE,
            scripted("CREATE TABLE d.PUBLIC.c (k INT)", "DROP DATABASE d"));

        assertFalse(engine.getStorageEngine().hasTable("D.PUBLIC.C"));
        assertEquals("OK", outcome("CREATE DATABASE d"));
        assertEquals("OK", outcome("CREATE TABLE d.PUBLIC.c (k INT)"));
    }

    @Test
    public void aTableOfADroppedSchemaIsNotStoredEither() {
        engine.execute("CREATE SCHEMA d.s");
        assertEquals("REFUSED SQL compilation error:\nSchema 'D.S' does not exist or not authorized. Your primary "
                + "role SYSADMIN must have USAGE or any other privilege granted on SCHEMA D.S.",
            scripted("CREATE TABLE d.s.c AS SELECT k FROM src.PUBLIC.t", "DROP SCHEMA d.s"));

        assertFalse(engine.getStorageEngine().hasTable("D.S.C"));
        assertEquals("OK", outcome("CREATE SCHEMA d.s"));
        assertEquals("OK", outcome("CREATE TABLE d.s.c (k INT)"));
    }

    @Test
    public void aSessionsOwnTableIsNotStoredInADatabaseDroppedMeanwhile() {
        StatementSession.bind(Long.valueOf(7));
        assertEquals(GONE,
            scripted("CREATE TEMPORARY TABLE d.PUBLIC.c AS SELECT k FROM src.PUBLIC.t", "DROP DATABASE d"));
        StatementSession.unbind();

        assertEquals("OK", outcome("CREATE DATABASE d"));
        StatementSession.bind(Long.valueOf(7));
        assertEquals("OK", outcome("CREATE TEMPORARY TABLE d.PUBLIC.c (k INT)"));
        assertEquals(0L, number("SELECT COUNT(*) FROM d.PUBLIC.c"));
    }

    @Test
    public void aNameTakenMeanwhileIsMetAsByAStatementBegunAfterwards() {
        assertEquals("REFUSED SQL compilation error:\nObject 'D.PUBLIC.C' already exists.",
            scripted("CREATE TABLE d.PUBLIC.c AS SELECT k FROM src.PUBLIC.t",
                "CREATE TABLE d.PUBLIC.c (other VARCHAR)"));
        assertEquals(0L, number("SELECT COUNT(other) FROM d.PUBLIC.c"), "the other session's table stands");

        assertEquals("OK", scripted("CREATE TABLE IF NOT EXISTS d.PUBLIC.e AS SELECT k FROM src.PUBLIC.t",
            "CREATE TABLE d.PUBLIC.e (other VARCHAR)"));
        assertEquals(0L, number("SELECT COUNT(other) FROM d.PUBLIC.e"), "the table that was there is kept");

        assertEquals("OK", scripted("CREATE OR REPLACE TABLE d.PUBLIC.f AS SELECT k FROM src.PUBLIC.t",
            "CREATE TABLE d.PUBLIC.f (other VARCHAR)"));
        assertEquals(2L, number("SELECT COUNT(k) FROM d.PUBLIC.f"), "the table made meanwhile is replaced");
    }

    @Test
    public void aTableWhosePlaceStoodIsStoredOnce() {
        assertEquals("OK", scripted("CREATE TABLE d.PUBLIC.c AS SELECT k FROM src.PUBLIC.t",
            "CREATE TABLE src.PUBLIC.elsewhere (k INT)"));

        assertEquals(2L, number("SELECT COUNT(*) FROM d.PUBLIC.c"));
        assertEquals(1, locals + alones, "it took what it stores its table under once");
    }
    @Test
    public void aSessionsOwnTableDroppedInADatabaseDroppedMeanwhileIsMissedAsTheDatabaseIs() {
        StatementSession.bind(Long.valueOf(7));
        assertEquals("OK", outcome("CREATE TEMPORARY TABLE d.PUBLIC.tmp (k INT)"));
        assertEquals(GONE, scripted("DROP TABLE d.PUBLIC.tmp", "DROP DATABASE d"));
        StatementSession.unbind();

        assertFalse(engine.getStorageEngine().hasTable("D.PUBLIC.TMP"));
        assertEquals("OK", outcome("CREATE DATABASE d"));
        StatementSession.bind(Long.valueOf(7));
        assertEquals("OK", outcome("CREATE TEMPORARY TABLE d.PUBLIC.tmp (k INT)"));
        // IF EXISTS forgives a table that is missing, not a database that is.
        assertEquals(GONE, scripted("DROP TABLE IF EXISTS d.PUBLIC.tmp", "DROP DATABASE d"));
        StatementSession.unbind();
        assertFalse(engine.getStorageEngine().hasTable("D.PUBLIC.TMP"));
    }

    @Test
    public void aSessionsOwnTableDroppedInADatabaseMadeAnewMeanwhileIsMissedAsATableIs() {
        StatementSession.bind(Long.valueOf(7));
        assertEquals("OK", outcome("CREATE TEMPORARY TABLE d.PUBLIC.tmp (k INT)"));
        assertEquals(NO_TABLE.replace("<T>", "D.PUBLIC.TMP"),
            scripted("DROP TABLE d.PUBLIC.tmp", "CREATE OR REPLACE DATABASE d"));
        assertEquals("OK", scripted("DROP TABLE IF EXISTS d.PUBLIC.tmp", "CREATE OR REPLACE DATABASE d"));

        assertEquals("OK", outcome("CREATE SCHEMA d.s"));
        assertEquals("OK", outcome("CREATE TEMPORARY TABLE d.s.tmp (k INT)"));
        assertEquals("REFUSED SQL compilation error:\nSchema 'D.S' does not exist or not authorized. Your primary "
                + "role SYSADMIN must have USAGE or any other privilege granted on SCHEMA D.S.",
            scripted("DROP TABLE d.s.tmp", "DROP SCHEMA d.s"));
        StatementSession.unbind();
        assertFalse(engine.getStorageEngine().hasTable("D.S.TMP"));
    }

    @Test
    public void aTableDroppedOrMadeAnewMeanwhileIsMetAsByAStatementBegunAfterwards() {
        assertEquals("OK", outcome("CREATE TABLE d.PUBLIC.c (k INT)"));
        assertEquals(GONE, scripted("DROP TABLE d.PUBLIC.c", "DROP DATABASE d"));
        assertEquals("OK", outcome("CREATE DATABASE d"));

        assertEquals("OK", outcome("CREATE TABLE d.PUBLIC.c (k INT)"));
        assertEquals(NO_TABLE.replace("<T>", "D.PUBLIC.C"),
            scripted("DROP TABLE d.PUBLIC.c", "DROP TABLE d.PUBLIC.c"));

        assertEquals("OK", outcome("CREATE TABLE d.PUBLIC.e (k INT)"));
        assertEquals("OK", scripted("DROP TABLE d.PUBLIC.e", "CREATE OR REPLACE TABLE d.PUBLIC.e (other VARCHAR)"));
        assertFalse(engine.getStorageEngine().hasTable("D.PUBLIC.E"), "the table made meanwhile is the one dropped");
        assertEquals("OK", outcome("CREATE TABLE d.PUBLIC.e (k INT)"));
        assertEquals(0L, number("SELECT COUNT(k) FROM d.PUBLIC.e"));
    }

    /** What the query of a statement calls: it counts its calls. */
    public static int poke(final int value) {
        CALLS.incrementAndGet();
        return value;
    }

    @Test
    public void aTableFromAQueryThatCallsAHandlerHoldsItsPlaceBeforeItReads() {
        CALLS.set(0);
        assertEquals("OK", outcome("""
            CREATE FUNCTION src.PUBLIC.poke(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'P.f' AS $$ class P {
            public static int f(int x) { return dev.frostlake.transaction.TableStoredWhereItsNameStandsTest.poke(x); }
            } $$
            """));

        assertEquals("OK", scripted("CREATE TABLE d.PUBLIC.c AS SELECT src.PUBLIC.poke(k) AS k FROM src.PUBLIC.t",
            "CREATE OR REPLACE DATABASE d"));

        // No gap is left between its query's end and the table's making for the other session's statement to run
        // in: that ran before the query, which is computed once.
        assertEquals(2, CALLS.get(), "the handler ran once for each row");
        assertEquals(2L, number("SELECT COUNT(*) FROM d.PUBLIC.c"), "the database that stands holds the table");
    }

    @Test
    public void aTableWhosePlaceStoodIsDroppedOnce() {
        StatementSession.bind(Long.valueOf(7));
        assertEquals("OK", outcome("CREATE TEMPORARY TABLE d.PUBLIC.tmp (k INT)"));
        assertEquals("OK", scripted("DROP TABLE d.PUBLIC.tmp", "CREATE TABLE src.PUBLIC.elsewhere (k INT)"));
        assertEquals(NO_TABLE.replace("<T>", "D.PUBLIC.TMP"), outcome("DROP TABLE d.PUBLIC.tmp"));
    }
}
