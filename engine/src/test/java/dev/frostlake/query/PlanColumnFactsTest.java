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

package dev.frostlake.query;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a plan asks of a table's every row - the days a date column spans, whether a column holds nothing but
 * NULLs, the one value it holds, the numbers a read into a structured column reaches - is read from the rows once
 * for any number of queries over an unchanged table, in whatever session, and again once the rows are written. A
 * transaction that changed the table reads its own view of the rows, keeps what they say until it changes them
 * again, and shares it with no other session. Each test runs with the engine's data held for a whole statement
 * and with statements computing beside one another ({@code concurrency.parallelWrites}).
 *
 * <p>The engine is the test's own and runs each statement on the test's thread, which is the thread whose readings
 * are counted.
 */
public class PlanColumnFactsTest {

    /** Each answer is typed by what the plan knows of the column under it. */
    private static final String TYPES = "SELECT DISTINCT SYSTEM$TYPEOF(DAYOFYEAR(day)), SYSTEM$TYPEOF(LENGTH(note)),"
        + " SYSTEM$TYPEOF(shape:n + 1) FROM seen";

    /** The days of January and February, no note, and small numbers. */
    private static final String NARROW = "NUMBER(4,0)[SB1], NUMBER(18,0)[SB1], NUMBER(38,0)[SB1]";

    /** A day in June, a note and a number of twelve digits among them. */
    private static final String WIDE = "NUMBER(4,0)[SB2], NUMBER(18,0)[SB8], NUMBER(38,0)[SB8]";

    /** How many facts {@link #TYPES} asks of the table's rows. */
    private static final long ASKED = 4;

    private static final String ROW = "INSERT INTO seen SELECT %s, '%s'::DATE, '2031-03-04 05:06:07 +0000'::TIMESTAMP_LTZ,"
        + " %s, %s, OBJECT_CONSTRUCT('n', %s)::OBJECT(n NUMBER(38,0))";

    private static final String PART = "SELECT id, SPLIT_PART('a,b,c', ',', ratio::NUMBER(4,2)) FROM seen ORDER BY id";

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private SessionContext other;

    private void open(final boolean parallel) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallel));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        session = engine.createSession();
        run(session, "CREATE DATABASE fact_db");
        run(session, "USE SCHEMA fact_db.PUBLIC");
        run(session, "ALTER SESSION SET TIMEZONE = 'UTC'");
        run(session, "CREATE TABLE seen (id INT, day DATE, lz TIMESTAMP_LTZ, note VARCHAR, ratio FLOAT,"
            + " shape OBJECT(n NUMBER(38,0)))");
        run(session, "CREATE TABLE beside (k INT)");
        run(session, "INSERT INTO seen SELECT SEQ4(), DATEADD(day, SEQ4(), '2026-01-01'::DATE),"
            + " DATEADD(hour, SEQ4() * 7, '2026-01-01 00:00:00 +0000'::TIMESTAMP_LTZ), NULL, 1.5,"
            + " OBJECT_CONSTRUCT('n', SEQ4())::OBJECT(n NUMBER(38,0)) FROM TABLE(GENERATOR(ROWCOUNT => 40))");
        other = engine.createSession();
        run(other, "USE SCHEMA fact_db.PUBLIC");
        run(other, "ALTER SESSION SET TIMEZONE = 'UTC'");
    }

    @AfterEach
    public void shutTheEngineDown() {
        if (engine != null) {
            engine.shutdown();
        }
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theRowsAreReadOnceForAnyNumberOfQueries(final boolean parallel) {
        open(parallel);
        assertReads(ASKED, NARROW, session, TYPES);
        for (int i = 0; i < 5; i++) {
            assertReads(0, NARROW, session, TYPES);
        }
        assertReads(0, NARROW, other, TYPES);
        // Another statement asks of other columns, once.
        final String counted = "SELECT COUNT(*), MIN(DAYOFYEAR(day)), MAX(DAYOFYEAR(day)) FROM seen"
            + " WHERE day >= '2026-01-01'::DATE AND id < 20 OR day = '2026-03-01'::DATE";
        assertReads(3, "20, 1, 20", session, counted);
        assertReads(0, "20, 1, 20", session, counted);
        assertReads(0, "20, 1, 20", other, counted);
        assertReads(0, NARROW, other, TYPES);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aWriteMakesTheNextQueryReadThemAgain(final boolean parallel) {
        open(parallel);
        assertReads(ASKED, NARROW, session, TYPES);

        run(session, String.format(ROW, "100", "1990-06-15", "'said'", "99999.25", "123456789012"));
        assertReads(ASKED, WIDE, session, TYPES);
        assertReads(0, WIDE, session, TYPES);
        assertReads(0, WIDE, other, TYPES);

        run(other, "UPDATE seen SET day = '2026-02-02'::DATE, note = NULL,"
            + " shape = OBJECT_CONSTRUCT('n', 5)::OBJECT(n NUMBER(38,0)) WHERE id = 100");
        assertReads(ASKED, NARROW, session, TYPES);
        assertReads(0, NARROW, other, TYPES);

        run(session, "UPDATE seen SET note = 'kept' WHERE id = 3");
        assertReads(ASKED, "NUMBER(4,0)[SB1], NUMBER(18,0)[SB8], NUMBER(38,0)[SB1]", other, TYPES);

        run(session, "DELETE FROM seen WHERE id = 3");
        assertReads(ASKED, NARROW, session, TYPES);
        assertReads(0, NARROW, session, TYPES);

        run(session, "TRUNCATE TABLE seen");
        run(session, String.format(ROW, "7", "2026-12-01", "'last'", "2", "70000"));
        assertReads(ASKED, "NUMBER(4,0)[SB2], NUMBER(18,0)[SB8], NUMBER(38,0)[SB4]", session, TYPES);
        assertReads(0, "NUMBER(4,0)[SB2], NUMBER(18,0)[SB8], NUMBER(38,0)[SB4]", other, TYPES);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTransactionKeepsWhatItsOwnRowsSay(final boolean parallel) {
        open(parallel);
        assertReads(ASKED, NARROW, session, TYPES);
        run(session, "BEGIN");
        run(session, "INSERT INTO beside VALUES (1)");
        assertReads(0, NARROW, session, TYPES);

        run(session, String.format(ROW, "200", "1985-07-01", "'mine'", "7", "5"));
        final String own = "NUMBER(4,0)[SB2], NUMBER(18,0)[SB8], NUMBER(38,0)[SB1]";
        assertReads(ASKED, own, session, TYPES);
        assertReads(0, own, session, TYPES);
        assertReads(0, NARROW, other, TYPES);

        run(session, "UPDATE seen SET shape = OBJECT_CONSTRUCT('n', 123456789012)::OBJECT(n NUMBER(38,0)) WHERE id = 1");
        assertReads(ASKED, WIDE, session, TYPES);
        assertReads(0, WIDE, session, TYPES);
        assertReads(0, NARROW, other, TYPES);

        run(session, "ROLLBACK");
        assertReads(0, NARROW, session, TYPES);
        assertReads(0, NARROW, other, TYPES);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCommitGivesEverySessionTheTransactionsRows(final boolean parallel) {
        open(parallel);
        assertReads(ASKED, NARROW, session, TYPES);
        run(session, "BEGIN");
        run(session, String.format(ROW, "200", "1985-07-01", "'mine'", "7", "123456789012"));
        assertReads(ASKED, WIDE, session, TYPES);
        assertReads(0, NARROW, other, TYPES);
        run(session, "COMMIT");
        assertReads(ASKED, WIDE, other, TYPES);
        assertReads(0, WIDE, session, TYPES);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementATransactionUndoesLeavesItsViewAsItWas(final boolean parallel) {
        open(parallel);
        run(session, "CREATE TABLE strict (id INT NOT NULL, day DATE, note VARCHAR, shape OBJECT(n NUMBER(38,0)))");
        run(session, "INSERT INTO strict SELECT id, day, note, shape FROM seen");
        final String types = TYPES.replace("FROM seen", "FROM strict");
        run(session, "BEGIN");
        run(session, "INSERT INTO strict (id, day) VALUES (300, '2026-02-10')");
        assertReads(ASKED, NARROW, session, types);
        assertEquals("DML operation to table STRICT failed on column ID with error: NULL result in a non-nullable"
            + " column", refusalOf(session, "INSERT INTO strict (id, day, note)"
            + " VALUES (301, '1990-06-15', 'said'), (NULL, '1990-06-15', 'said')"));
        assertEquals(NARROW, answer(session, types));
        assertEquals("41", answer(session, "SELECT COUNT(*) FROM strict"));
        run(session, "COMMIT");
        assertReads(ASKED, NARROW, other, types);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theDaysOfATimestampAreThoseOfTheSessionsZone(final boolean parallel) {
        open(parallel);
        final String days = "SELECT DISTINCT SYSTEM$TYPEOF(DAYOFYEAR(lz)) FROM seen";
        assertReads(2, "NUMBER(4,0)[SB1]", session, days);
        assertReads(0, "NUMBER(4,0)[SB1]", session, days);
        // The first instants fall on the last day of the year before, eleven hours behind.
        run(session, "ALTER SESSION SET TIMEZONE = 'Pacific/Pago_Pago'");
        assertReads(1, "NUMBER(4,0)[SB2]", session, days);
        assertReads(0, "NUMBER(4,0)[SB2]", session, days);
        assertReads(0, "NUMBER(4,0)[SB1]", other, days);
        run(session, "ALTER SESSION SET TIMEZONE = 'UTC'");
        assertReads(0, "NUMBER(4,0)[SB1]", session, days);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theOneValueAColumnHoldsFollowsTheRows(final boolean parallel) {
        open(parallel);
        final String refusal = "SQL compilation error:\nargument 3 to function SPLIT_PART needs to be an integer,"
            + " found: '1.5'";
        run(session, "DELETE FROM seen WHERE id > 1");
        assertEquals(refusal, refusalOf(session, PART));
        assertEquals(refusal, refusalOf(other, PART));
        run(session, "UPDATE seen SET ratio = 2");
        assertReads(3, "0, b | 1, b", session, PART);
        assertReads(0, "0, b | 1, b", other, PART);
        run(session, "BEGIN");
        run(session, "UPDATE seen SET ratio = 1.5");
        assertEquals(refusal, refusalOf(session, PART));
        assertReads(0, "0, b | 1, b", other, PART);
        run(session, "ROLLBACK");
        assertReads(0, "0, b | 1, b", session, PART);
    }

    /** The words a statement is refused in, whether the engine answers them or raises them. */
    private String refusalOf(final SessionContext in, final String sql) {
        try {
            final ExecutionResult result = engine.execute(sql, in);
            assertTrue(!result.isSuccess(), sql + " was answered");
            return result.getErrorMessage();
        } catch (final RuntimeException refused) {
            return refused.getMessage();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aVersionReadAtAPointIsReadWhereItStands(final boolean parallel) {
        open(parallel);
        final String then = "SELECT DISTINCT SYSTEM$TYPEOF(DAYOFYEAR(day)), SYSTEM$TYPEOF(LENGTH(note)) FROM seen"
            + " BEFORE(STATEMENT => LAST_QUERY_ID())";
        run(session, String.format(ROW, "100", "1990-06-15", "'said'", "99999.25", "123456789012"));
        assertEquals("NUMBER(4,0)[SB1], NUMBER(18,0)[SB1]", answer(session, then));
        assertReads(ASKED, WIDE, session, TYPES);
        assertReads(0, WIDE, session, TYPES);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aColumnDroppedAddedOrRenamedKeepsTheOthersFacts(final boolean parallel) {
        open(parallel);
        run(session, String.format(ROW, "100", "1990-06-15", "'said'", "99999.25", "123456789012"));
        assertReads(ASKED, WIDE, session, TYPES);
        run(session, "ALTER TABLE seen DROP COLUMN lz");
        assertReads(ASKED, WIDE, session, TYPES);
        assertReads(0, WIDE, other, TYPES);
        run(session, "ALTER TABLE seen ADD COLUMN more INT");
        assertReads(ASKED, WIDE, session, TYPES);
        run(session, "ALTER TABLE seen RENAME COLUMN note TO remark");
        assertReads(0, WIDE, session, TYPES.replace("note", "remark"));
        run(session, "ALTER TABLE seen DROP COLUMN day");
        run(session, "ALTER TABLE seen ADD COLUMN day DATE");
        // A column that holds no value has no days to read.
        assertReads(ASKED - 1, "NUMBER(4,0)[SB1], NUMBER(18,0)[SB8], NUMBER(38,0)[SB8]", session,
            TYPES.replace("note", "remark"));
        run(session, "CREATE OR REPLACE TABLE seen (id INT, day DATE, note VARCHAR, shape OBJECT(n NUMBER(38,0)))");
        run(session, "INSERT INTO seen (id, day) VALUES (1, '2026-01-05')");
        assertReads(ASKED, NARROW, session, TYPES);
        assertReads(0, NARROW, other, TYPES);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aDynamicTablesQueryIsPlannedOverFactsReadOnce(final boolean parallel) {
        open(parallel);
        run(session, "CREATE WAREHOUSE IF NOT EXISTS fact_wh");
        run(session, "CREATE DYNAMIC TABLE seen_days TARGET_LAG = '1 hour' WAREHOUSE = fact_wh AS"
            + " SELECT id, day, note, DAYOFYEAR(day) AS doy FROM seen");
        final String types = "SELECT DISTINCT SYSTEM$TYPEOF(doy), SYSTEM$TYPEOF(DAYOFYEAR(day)),"
            + " SYSTEM$TYPEOF(LENGTH(note)) FROM seen_days";
        final String rows = "SELECT COUNT(*), MAX(doy), COUNT(note) FROM seen_days WHERE day >= '2026-01-03'::DATE";
        final String narrow = "NUMBER(4,0)[SB1], NUMBER(4,0)[SB1], NUMBER(18,0)[SB1]";
        assertEquals(narrow, answer(session, types));
        for (int i = 0; i < 3; i++) {
            assertReads(0, narrow, session, types);
            assertReads(0, "38, 40, 0", session, rows);
            assertReads(0, "38, 40, 0", other, rows);
        }
        // The table's columns are typed by its query's plan over the rows the query reads now; its rows are
        // those of its last refresh.
        run(session, String.format(ROW, "100", "1990-06-15", "'said'", "2", "6"));
        final String wide = "NUMBER(4,0)[SB2], NUMBER(4,0)[SB2], NUMBER(18,0)[SB8]";
        assertEquals(wide, answer(session, types));
        assertReads(0, wide, session, types);
        assertReads(0, "38, 40, 0", session, rows);
        run(session, "ALTER DYNAMIC TABLE seen_days REFRESH");
        assertEquals(wide, answer(session, types));
        assertReads(0, wide, other, types);
        assertReads(0, "38, 40, 0", other, rows);
    }
}
