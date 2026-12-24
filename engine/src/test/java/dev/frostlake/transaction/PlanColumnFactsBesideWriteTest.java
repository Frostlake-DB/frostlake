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
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a plan asked of a table's rows is not what a statement goes on with once the rows are written while it runs
 * ({@code concurrency.parallelWrites}): a statement that computes without holding the engine's data plans over
 * the facts kept with the rows, another session's write lands while it reads them, and the run it then makes again
 * asks the written rows - its answer is the one their facts give, and the statements after it find those facts
 * kept. The other session acts from inside a function the statement calls for its first row.
 */
public class PlanColumnFactsBesideWriteTest {

    private static final long PATIENCE_SECONDS = 10;

    /** A part of a text by a column's number: the plan takes the number from the rows where they hold one alone. */
    private static final String LISTED = "LISTAGG(SPLIT_PART('a,b,c', ',', ratio::NUMBER(4,2)), '|') WITHIN GROUP (ORDER BY k)";

    private static final String PARTS = "SELECT " + LISTED + " FROM seen";

    /** How many facts {@link #PARTS} asks of the table's rows. */
    private static final long ASKED = 2;

    /** What another session writes while the statement runs: a second ratio. */
    private static final String OTHER = "INSERT INTO seen VALUES (10, 1.5)";

    private static ConcurrentDatabaseEngine shared;
    private static SessionContext other;
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static volatile boolean applied;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the statement's function does on its first call: another session runs its statement, to the end. */
    public static int poke(final int value) {
        if (CALLS.getAndIncrement() == 0) {
            final Thread acting = new Thread(new Runnable() {
                @Override
                public void run() {
                    shared.execute(OTHER, other);
                }
            });
            acting.start();
            try {
                acting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            applied = !acting.isAlive();
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        shared = engine;
        CALLS.set(0);
        applied = false;
        session = engine.createSession();
        run(session, "CREATE DATABASE d");
        run(session, "USE d.PUBLIC");
        run(session, "CREATE TABLE seen (k INT, ratio FLOAT)");
        run(session, "CREATE TABLE beside (k INT)");
        run(session, "CREATE TABLE log (k INT, part VARCHAR)");
        run(session, "INSERT INTO seen VALUES (1, 2), (2, 2), (3, 2)");
        run(session, "CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { public static int f(int x) { "
            + "return dev.frostlake.transaction.PlanColumnFactsBesideWriteTest.poke(x); } } $$");
        other = engine.createSession();
        run(other, "USE d.PUBLIC");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private void run(final SessionContext in, final String sql) {
        final ExecutionResult result = engine.execute(sql, in);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    /** A query's rows, cells joined by a comma and rows by a bar. */
    private String answer(final SessionContext in, final String sql) {
        final StringBuilder rows = new StringBuilder();
        for (final Row row : engine.executeQuery(sql, in).getRows()) {
            final StringBuilder cells = new StringBuilder();
            for (final Object value : row.getValues()) {
                cells.append(cells.length() > 0 ? ", " : "").append(value);
            }
            rows.append(rows.length() > 0 ? " | " : "").append(cells);
        }
        return rows.toString();
    }

    /** Asserts a query's answer and how many times it read a table's every row for a fact. */
    private void assertReads(final long readings, final String expected, final SessionContext in, final String sql) {
        final long before = TableStorage.factsDrawn();
        assertEquals(expected, answer(in, sql));
        assertEquals(readings, TableStorage.factsDrawn() - before, "readings of every row by " + sql);
    }

    @Test
    public void aTransactionsQueryIsPlannedAgainOverTheRowsWrittenWhileItRan() {
        run(session, "BEGIN");
        run(session, "INSERT INTO beside VALUES (1)");
        assertReads(ASKED, "b|b|b", session, PARTS);
        assertReads(0, "b|b|b", session, PARTS);

        final String parts = answer(session, "SELECT SUM(poke(k)), " + LISTED + " FROM seen");

        assertTrue(applied, "the other session's statement applied while the query ran");
        assertEquals("16, |||", parts, "the run made again asked the written rows, which hold two ratios");
        assertEquals(7, CALLS.get(), "the query ran over three rows, then again over four");
        assertReads(0, "|||", session, PARTS);
        assertReads(0, "|||", other, PARTS);
        run(session, "COMMIT");
    }

    @Test
    public void aStatementComputingBesideAWriteWritesWhatTheWrittenRowsSay() {
        assertReads(ASKED, "b|b|b", session, PARTS);

        run(session, "INSERT INTO log SELECT poke(k), SPLIT_PART('a,b,c', ',', ratio::NUMBER(4,2)) FROM seen");

        assertTrue(applied, "the other session's statement applied while the statement computed");
        assertEquals("4, 4, 16", answer(session, "SELECT COUNT(*), COUNT_IF(part = ''), SUM(k) FROM log"));
        assertEquals(7, CALLS.get(), "the statement computed over three rows, then again over four");
        assertReads(0, "|||", other, PARTS);
    }
}
