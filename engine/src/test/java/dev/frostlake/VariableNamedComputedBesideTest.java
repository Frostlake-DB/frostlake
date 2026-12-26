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
package dev.frostlake;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DML statement of a block that names a table through a variable of the block, {@code IDENTIFIER(:t)}, computes
 * beside other sessions' statements as the statement that has the name written in it does
 * ({@code concurrency.parallelWrites}): it holds the rows of the tables it changes and no more of the data, and
 * what it read is looked at again before it stores a row. A name that is not known as the statement begins keeps
 * the statement holding all of the data.
 */
public class VariableNamedComputedBesideTest {

    private static final long PATIENCE_SECONDS = 120;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private ConcurrentDatabaseEngine engine;
    private SessionContext other;
    private SessionContext writer;

    /** What a held statement calls: it stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        engine = engine(true);
        other = engine.createSession();
        prepare(engine, other);
        writer = engine.createSession();
        engine.execute("USE d.PUBLIC", writer);
    }

    private static ConcurrentDatabaseEngine engine(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return new ConcurrentDatabaseEngine(new EngineConfig(properties));
    }

    private static void prepare(final ConcurrentDatabaseEngine on, final SessionContext in) {
        on.execute("CREATE DATABASE d", in);
        on.execute("USE d.PUBLIC", in);
        on.execute("CREATE TABLE read_t (k INT)", in);
        on.execute("INSERT INTO read_t VALUES (1), (2), (3)", in);
        on.execute("CREATE TABLE other_t (k INT)", in);
        on.execute("CREATE TABLE tracked (k INT)", in);
        on.execute("CREATE STREAM tracked_s ON TABLE tracked", in);
        on.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ class H { "
            + "public static int f(int x) throws Exception { "
            + "return dev.frostlake.VariableNamedComputedBesideTest.hold(x); } } $$", in);
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private static long number(final ConcurrentDatabaseEngine on, final SessionContext in, final String sql) {
        return ((Number) on.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    private long number(final String sql) {
        return number(engine, writer, sql);
    }

    @Test
    public void aTargetNamedByAVariableIsComputedHoldingItsRows() {
        final long unnamed = EngineDataLock.unnamedReads();
        final long takes = EngineDataLock.rowTakes();
        engine.execute("DECLARE t VARCHAR DEFAULT 'other_t'; "
            + "BEGIN INSERT INTO IDENTIFIER(:t) SELECT k FROM read_t WHERE k > 1; END", writer);
        assertEquals(takes + 1, EngineDataLock.rowTakes(), "the table's rows, not all of the data");
        assertEquals(2L, number("SELECT COUNT(*) FROM other_t"));
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no statement read rows it had not named");
    }

    @Test
    public void aSourceNamedByAVariableIsComputedHoldingTheRowsOfTheTableWritten() {
        final long unnamed = EngineDataLock.unnamedReads();
        final long takes = EngineDataLock.rowTakes();
        engine.execute("DECLARE s VARCHAR DEFAULT 'd.public.read_t'; t VARCHAR DEFAULT '\"OTHER_T\"'; "
            + "BEGIN INSERT INTO other_t SELECT k FROM IDENTIFIER(:s); "
            + "UPDATE IDENTIFIER(:t) SET k = k + (SELECT COUNT(*) FROM IDENTIFIER(:s)); "
            + "DELETE FROM IDENTIFIER(:t) WHERE k = 4; "
            + "MERGE INTO IDENTIFIER(:t) o USING IDENTIFIER(:s) r ON o.k = r.k + 3 "
            + "WHEN MATCHED THEN UPDATE SET k = 0 WHEN NOT MATCHED THEN INSERT (k) VALUES (r.k); END", writer);
        assertEquals(takes + 4, EngineDataLock.rowTakes(), "each statement held its table's rows");
        assertEquals(3L, number("SELECT COUNT(*) FROM other_t"));
        assertEquals(1L, number("SELECT SUM(k) FROM other_t"));
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no statement read rows it had not named");
    }

    @Test
    public void aNameOfAnOpenTransactionIsComputedBesideOthers() {
        final long takes = EngineDataLock.rowTakes();
        engine.execute("DECLARE t VARCHAR DEFAULT 'other_t'; BEGIN BEGIN TRANSACTION; "
            + "INSERT INTO IDENTIFIER(:t) SELECT k FROM read_t; "
            + "INSERT INTO IDENTIFIER(:t) SELECT k + 10 FROM read_t; COMMIT; END", writer);
        assertTrue(EngineDataLock.rowTakes() > takes, "the transaction ended holding its table's rows");
        assertEquals(6L, number("SELECT COUNT(*) FROM other_t"));
    }

    @Test
    public void aNameGivenAfreshIsReadEachTimeTheStatementRuns() {
        engine.execute("DECLARE t VARCHAR; BEGIN "
            + "FOR i IN 1 TO 2 DO "
            + "t := IFF(i = 1, 'other_t', 'tracked'); "
            + "INSERT INTO IDENTIFIER(:t) SELECT k + :i FROM read_t; END FOR; END", writer);
        assertEquals(9L, number("SELECT SUM(k) FROM other_t"));
        assertEquals(12L, number("SELECT SUM(k) FROM tracked"));
        assertEquals(3L, number("SELECT COUNT(*) FROM tracked_s"));
    }

    @Test
    public void rowsReadThroughANameAreLookedAtAgainBeforeARowIsStored() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread insert = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("DECLARE s VARCHAR DEFAULT 'read_t'; t VARCHAR DEFAULT 'other_t'; "
                        + "BEGIN INSERT INTO IDENTIFIER(:t) SELECT hold(k) FROM IDENTIFIER(:s); END", writer);
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        insert.start();
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the statement is in the middle");
        // Another session changes the table the name stands for: it is not kept waiting, and the statement
        // starts over.
        engine.execute("INSERT INTO read_t VALUES (4)", other);
        release.countDown();
        insert.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(4L, number("SELECT COUNT(*) FROM other_t"), "the rows as they stood when it stored them");
        assertEquals(10L, number("SELECT SUM(k) FROM other_t"));
    }

    @Test
    public void aNameNotKnownAsTheStatementBeginsIsRunAsBefore() {
        final long takes = EngineDataLock.rowTakes();
        engine.execute("DECLARE c VARCHAR DEFAULT 'k'; "
            + "BEGIN INSERT INTO other_t SELECT IDENTIFIER(:c) FROM read_t; END", writer);
        assertEquals(takes, EngineDataLock.rowTakes(), "all of the data, as before");
        assertEquals(3L, number("SELECT COUNT(*) FROM other_t"));
    }

    @Test
    public void aStreamNamedByAVariableMovesOnAsItDoesWhereStatementsRunOneAtATime() {
        final ConcurrentDatabaseEngine serial = engine(false);
        try {
            final SessionContext in = serial.createSession();
            prepare(serial, in);
            final String[] script = {
                "INSERT INTO tracked VALUES (1), (2), (3)",
                "DECLARE s VARCHAR DEFAULT 'tracked_s'; "
                    + "BEGIN INSERT INTO other_t SELECT k FROM IDENTIFIER(:s); END",
                "INSERT INTO tracked VALUES (4)",
                "DECLARE s VARCHAR DEFAULT 'tracked_s'; t VARCHAR DEFAULT 'other_t'; BEGIN BEGIN TRANSACTION; "
                    + "INSERT INTO IDENTIFIER(:t) SELECT k FROM IDENTIFIER(:s); COMMIT; END",
            };
            for (final String statement : script) {
                serial.execute(statement, in);
                engine.execute(statement, writer);
            }
            assertEquals(number(serial, in, "SELECT COUNT(*) FROM other_t"), number("SELECT COUNT(*) FROM other_t"));
            assertEquals(number(serial, in, "SELECT COUNT(*) FROM tracked_s"),
                number("SELECT COUNT(*) FROM tracked_s"));
        } finally {
            serial.shutdown();
        }
    }
}
