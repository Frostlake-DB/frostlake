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
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement that changes one database holds that database alone ({@code concurrency.parallelWrites}), while a
 * query of another database may be in the middle of reading it. Where the statement would change what the other
 * database holds too - a stream's source, a materialized view's validity, a foreign key, a table's change tracking -
 * it runs holding the engine alone, after the query has ended; where it changes its own database only, it runs
 * beside the query. A statement that reads another database - a table made from its rows, a clone of a table or of
 * the whole database - reads it as another statement left it, never in the middle of a change. The statements run as
 * blocks, whose statements are judged one by one; the query, or the change, is kept in the middle by a function it
 * calls.
 */
public class CrossDatabaseDdlTest {

    private static final long PATIENCE_SECONDS = 120;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private ConcurrentDatabaseEngine engine;
    private SessionContext inA;
    private SessionContext inB;

    /** What the held query calls: it stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        inA = engine.createSession();
        for (final String database : new String[] {"a", "b"}) {
            engine.execute("CREATE DATABASE " + database, inA);
            engine.execute("USE " + database + ".PUBLIC", inA);
            engine.execute("CREATE TABLE t (k INT PRIMARY KEY)", inA);
            engine.execute("CREATE TABLE u (k INT)", inA);
            engine.execute("INSERT INTO t VALUES (1), (2), (3)", inA);
        }
        engine.execute("CREATE FUNCTION b.public.hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ "
            + "class H { "
            + "public static int f(int x) throws Exception { "
            + "return dev.frostlake.transaction.CrossDatabaseDdlTest.hold(x); } } $$", inA);
        engine.execute("USE a.PUBLIC", inA);
        inB = engine.createSession();
        engine.execute("USE b.PUBLIC", inB);
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private Thread running(final SessionContext in, final String sql, final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute(sql, in);
                } catch (final Throwable e) {
                    failed.compareAndSet(null, e);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** A query of database B, held in the middle of reading it. */
    private Thread readingB(final AtomicReference<Throwable> failed) throws InterruptedException {
        final Thread reading = running(inB, """
            DECLARE
              c INT;
            BEGIN
              SELECT COUNT(*) INTO :c FROM t WHERE hold(k) > 0;
              RETURN c;
            END;""", failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query of database B is in the middle");
        return reading;
    }

    /** Runs a statement of database A while B is read: it waits where it changes B too, and runs beside if not. */
    private void changingA(final String statement, final boolean waits) throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread reading = readingB(failed);
        final Thread changing = running(inA, "BEGIN " + statement + "; END;", failed);
        if (waits) {
            changing.join(300);
            assertTrue(changing.isAlive(), statement + " waits for the query of database B, which it changes too");
        } else {
            changing.join(TimeUnit.SECONDS.toMillis(30));
            assertFalse(changing.isAlive(), statement + " ran beside the query of database B, which it leaves");
        }
        assertTrue(reading.isAlive());
        release.countDown();
        reading.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        changing.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertFalse(changing.isAlive());
        assertNull(failed.get(), String.valueOf(failed.get()));
    }

    /** Runs a statement of database A while a statement of B is in the middle of adding rows: it waits for them. */
    private void readingBWhileItIsWritten(final String statement) throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread writing = running(inB,
            "BEGIN INSERT INTO t SELECT hold(k) + 10 FROM t WHERE SYSTEM$TYPEOF(k) IS NOT NULL; END;", failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the change of database B is in the middle");
        final Thread reading = running(inA, "BEGIN " + statement + "; END;", failed);
        reading.join(300);
        assertTrue(reading.isAlive(), statement + " waits for the change of database B it reads");
        release.countDown();
        writing.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        reading.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertFalse(reading.isAlive());
        assertNull(failed.get(), String.valueOf(failed.get()));
    }

    private long number(final String sql) {
        return ((Number) engine.executeQuery(sql, inA).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void aRenameOfATableNoOtherDatabaseNamesRunsBeside() throws InterruptedException {
        changingA("ALTER TABLE t RENAME TO t2", false);
        assertEquals(3L, number("SELECT COUNT(*) FROM a.public.t2"));
    }

    @Test
    public void aRenameOfATableAStreamOfAnotherDatabaseRecordsWaits() throws InterruptedException {
        engine.execute("CREATE STREAM b.public.s ON TABLE a.public.t", inA);
        changingA("ALTER TABLE t RENAME TO t2", true);
        engine.execute("INSERT INTO a.public.t2 VALUES (4)", inA);
        assertEquals(1L, number("SELECT COUNT(*) FROM b.public.s"), "the stream follows the table it records");
    }

    @Test
    public void aSwapOfATableAMaterializedViewOfAnotherDatabaseReadsWaits() throws InterruptedException {
        engine.execute("CREATE MATERIALIZED VIEW b.public.mv AS SELECT k FROM a.public.t", inA);
        changingA("ALTER TABLE t SWAP WITH u", true);
    }

    @Test
    public void aRenameOfATableAForeignKeyOfAnotherDatabaseReferencesWaits() throws InterruptedException {
        engine.execute("CREATE TABLE b.public.child (k INT REFERENCES a.public.t (k))", inA);
        changingA("ALTER TABLE t RENAME TO t2", true);
    }

    @Test
    public void aDropOfATableAForeignKeyOfAnotherDatabaseReferencesWaits() throws InterruptedException {
        engine.execute("CREATE TABLE b.public.child (k INT REFERENCES a.public.t (k))", inA);
        changingA("DROP TABLE t", true);
    }

    @Test
    public void aReplacedTableAForeignKeyOfAnotherDatabaseReferencesWaits() throws InterruptedException {
        engine.execute("CREATE TABLE b.public.child (k INT REFERENCES a.public.t (k))", inA);
        changingA("CREATE OR REPLACE TABLE t (k INT PRIMARY KEY)", true);
    }

    @Test
    public void aDroppedKeyAForeignKeyOfAnotherDatabaseReferencesWaits() throws InterruptedException {
        engine.execute("CREATE TABLE b.public.child (k INT REFERENCES a.public.t (k))", inA);
        changingA("ALTER TABLE t DROP PRIMARY KEY", true);
    }

    /** What waits for the other database has changed nothing of its own: the key a child beside it holds is there. */
    private void nothingChangedMeanwhile(final String statement) throws InterruptedException {
        engine.execute("CREATE TABLE a.public.child (k INT REFERENCES a.public.t (k))", inA);
        engine.execute("CREATE TABLE b.public.child (k INT REFERENCES a.public.t (k))", inA);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread reading = readingB(failed);
        final Thread changing = running(inA, "BEGIN " + statement + "; END;", failed);
        changing.join(1000);
        assertTrue(changing.isAlive());
        final Schema held = engine.getEngine().getCatalog().databaseExact("A").schemaExact("PUBLIC");
        assertTrue(held.tableExact("T") != null && !held.tableExact("T").getPrimaryKeys().isEmpty(),
            statement + " has not begun");
        assertTrue(held.tableExact("CHILD").getColumns().get(0).getReferencedTable() != null
            || !held.tableExact("CHILD").getForeignKeys().isEmpty(), statement + " has dropped no key yet");
        release.countDown();
        reading.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        changing.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        for (final String database : new String[] {"A", "B"}) {
            final Table child = engine.getEngine().getCatalog().databaseExact(database).schemaExact("PUBLIC")
                .tableExact("CHILD");
            assertTrue(child.getColumns().get(0).getReferencedTable() == null && child.getForeignKeys().isEmpty(),
                statement + " took the key of " + database);
        }
    }

    @Test
    public void aDropTakesTheEngineBeforeItDropsAKey() throws InterruptedException {
        nothingChangedMeanwhile("DROP TABLE t");
    }

    @Test
    public void aDropIfItExistsIsNotForgivenTheEngineItAsksFor() throws InterruptedException {
        nothingChangedMeanwhile("DROP TABLE IF EXISTS t");
    }

    @Test
    public void aReplacementTakesTheEngineBeforeItDropsAKey() throws InterruptedException {
        nothingChangedMeanwhile("CREATE OR REPLACE TABLE t (k INT)");
    }

    @Test
    public void aDroppedKeyTakesTheEngineBeforeItGoes() throws InterruptedException {
        nothingChangedMeanwhile("ALTER TABLE t DROP PRIMARY KEY");
    }

    @Test
    public void aReplacedTableAMaterializedViewOfAnotherDatabaseReadsWaits() throws InterruptedException {
        engine.execute("CREATE MATERIALIZED VIEW b.public.mv AS SELECT k FROM a.public.t", inA);
        changingA("CREATE OR REPLACE TABLE t (k INT)", true);
    }

    @Test
    public void aRenamedColumnAForeignKeyOfAnotherDatabaseReferencesWaits() throws InterruptedException {
        engine.execute("CREATE TABLE b.public.child (k INT REFERENCES a.public.t (k))", inA);
        changingA("ALTER TABLE t RENAME COLUMN k TO j", true);
    }

    @Test
    public void aStreamOnAViewOverAnotherDatabasesTableWaits() throws InterruptedException {
        engine.execute("CREATE VIEW a.public.v AS SELECT k FROM b.public.t", inA);
        changingA("CREATE STREAM s ON VIEW v", true);
    }

    @Test
    public void aDatabaseThatIsNotThereIsAnsweredAsWithoutParallelWrites() {
        final ConcurrentDatabaseEngine serial = new ConcurrentDatabaseEngine(new EngineConfig(new Properties()));
        try {
            final SessionContext alone = serial.createSession();
            serial.execute("CREATE DATABASE a", alone);
            serial.execute("USE a.PUBLIC", alone);
            for (final String statement : new String[] {"DROP DATABASE IF EXISTS nosuch", "DROP DATABASE nosuch",
                "DROP TABLE IF EXISTS nosuch.public.t", "ALTER TABLE IF EXISTS nosuch.public.t RENAME TO t2",
                "CREATE OR REPLACE TABLE nosuch.public.t (k INT)"}) {
                assertEquals(refusal(serial, alone, statement), refusal(engine, inA, statement), statement);
            }
            assertNull(refusal(engine, inA, "DROP DATABASE IF EXISTS nosuch"), "IF EXISTS asks for nothing");
        } finally {
            serial.shutdown();
        }
    }

    @Test
    public void aStreamOnAViewWhoseTableIsGoneIsRefusedAsWithoutParallelWrites() {
        final ConcurrentDatabaseEngine serial = new ConcurrentDatabaseEngine(new EngineConfig(new Properties()));
        try {
            final SessionContext alone = serial.createSession();
            serial.execute("CREATE DATABASE a", alone);
            serial.execute("USE a.PUBLIC", alone);
            for (final String step : new String[] {"CREATE TABLE gone (k INT)",
                "CREATE VIEW broken AS SELECT k FROM gone", "DROP TABLE gone"}) {
                serial.execute(step, alone);
                engine.execute(step, inA);
            }
            final String expected = refusal(serial, alone, "CREATE STREAM s ON VIEW broken");
            assertTrue(expected != null, "the stream is refused");
            assertEquals(expected, refusal(engine, inA, "CREATE STREAM s ON VIEW broken"));
        } finally {
            serial.shutdown();
        }
    }

    /** What an engine answers a statement it refuses, or null where it runs it. */
    private static String refusal(final ConcurrentDatabaseEngine on, final SessionContext in, final String sql) {
        try {
            on.execute(sql, in);
            return null;
        } catch (final RuntimeException e) {
            return e.getMessage();
        }
    }

    @Test
    public void aTableMadeFromAnotherDatabasesRowsReadsThemWhole() throws InterruptedException {
        readingBWhileItIsWritten("CREATE TABLE c AS SELECT k FROM b.public.t");
        assertEquals(6L, number("SELECT COUNT(*) FROM a.public.c"));
    }

    @Test
    public void aCloneOfAnotherDatabasesTableReadsItWhole() throws InterruptedException {
        readingBWhileItIsWritten("CREATE TABLE c CLONE b.public.t");
        assertEquals(6L, number("SELECT COUNT(*) FROM a.public.c"));
    }

    @Test
    public void aCloneOfAnotherDatabaseReadsItWhole() throws InterruptedException {
        readingBWhileItIsWritten("CREATE DATABASE c CLONE b");
        assertEquals(6L, number("SELECT COUNT(*) FROM c.public.t"));
    }

    @Test
    public void aDroppedDatabaseWaitsForAChangeOfAnotherDatabase() throws InterruptedException {
        // A statement of B may be making a reference into A: the drop looks for references from outside once it
        // has ended, holding all of the data.
        readingBWhileItIsWritten("DROP DATABASE a");
        assertEquals(0L, number("SELECT COUNT(*) FROM b.INFORMATION_SCHEMA.DATABASES WHERE DATABASE_NAME = 'A'"));
    }

}
