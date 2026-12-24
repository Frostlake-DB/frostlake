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

package dev.frostlake.expressions;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.executor.expressions.ValueCaster;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A text constant cast to a date, a time or a timestamp is converted once for the rows of a statement, not once
 * for each row: counted by the texts the casts read ({@link ValueCaster#temporalTextsRead}). What the statement
 * answers is what converting it for each row answers: under the session of the statement that runs, with a text
 * no reading takes refused when a row reaches its cast and only then.
 *
 * <p>The engine is the test's own and runs each statement on the test's thread, whose conversions are counted.
 */
public class ConstantCastConversionsTest {

    private static final int FEW = 40;

    private static final int MANY = 120;

    private DatabaseEngine engine;

    @BeforeEach
    public void createTheTables() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE fold_db");
        run("USE DATABASE fold_db");
        run("CREATE SCHEMA fold_schema");
        run("USE SCHEMA fold_schema");
        for (final int rows : new int[] {FEW, MANY}) {
            run("CREATE TABLE seen_" + rows + " AS SELECT SEQ4() AS id,"
                + " DATEADD(hour, SEQ4(), '2026-05-27 00:00:00'::TIMESTAMP_NTZ) AS at,"
                + " IFF(MOD(SEQ4(), 4) = 0, NULL, 'x') AS s,"
                + " TO_VARCHAR(DATEADD(hour, SEQ4(), '2026-05-27 00:00:00'::TIMESTAMP_NTZ)) AS written"
                + " FROM TABLE(GENERATOR(ROWCOUNT => " + rows + "))");
        }
        run("CREATE TABLE seen_none (id INT, at TIMESTAMP_NTZ, s VARCHAR, written VARCHAR)");
    }

    @AfterEach
    public void shutTheEngineDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private String answer(final String sql) {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            text.append(text.length() == 0 ? "" : "; ").append(row.getValues());
        }
        return text.toString();
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }, sql).getMessage();
    }

    /** The texts read as a date, a time or a timestamp while a statement runs for the second time. */
    private long textsRead(final String sql, final String expected) {
        assertEquals(expected, answer(sql), sql);
        final long before = ValueCaster.temporalTextsRead();
        assertEquals(expected, answer(sql), sql);
        return ValueCaster.temporalTextsRead() - before;
    }

    @Test
    public void aConstantCastInAFilterIsConvertedOnceForTheRowsHoweverMany() {
        final String filter = " WHERE at >= CAST('2026-05-28 00:00:00.000' AS TIMESTAMP_NTZ) - INTERVAL '12 HOUR'";
        // The statement's plan reads the constant too, rows or none; its rows add one conversion, not one each.
        final long planned = textsRead("SELECT COUNT(*) FROM seen_none" + filter, "[0]");
        assertEquals(planned + 1, textsRead("SELECT COUNT(*) FROM seen_" + FEW + filter, "[28]"));
        assertEquals(planned + 1, textsRead("SELECT COUNT(*) FROM seen_" + MANY + filter, "[108]"));
    }

    @Test
    public void aConstantCastInASelectListIsConvertedOnceForTheRowsHoweverMany() {
        final String items = "SELECT id, '2026-05-28 00:00:00'::TIMESTAMP_NTZ FROM seen_";
        assertEquals(0, engine.executeQuery(items + "none").getRows().size());
        final long before = ValueCaster.temporalTextsRead();
        assertEquals(0, engine.executeQuery(items + "none").getRows().size());
        assertEquals(0, ValueCaster.temporalTextsRead() - before, "no row, no conversion");
        assertEquals(FEW, engine.executeQuery(items + FEW).getRows().size());
        assertEquals(1, ValueCaster.temporalTextsRead() - before);
        assertEquals(MANY, engine.executeQuery(items + MANY).getRows().size());
        assertEquals(2, ValueCaster.temporalTextsRead() - before);
    }

    @Test
    public void everyConstantCastOfAStatementIsConvertedAsOftenForFewRowsAsForMany() {
        final String casts = " WHERE at >= '2026-05-28T00:00:00.000Z'::TIMESTAMP_NTZ"
            + " AND at < '2026-06-15'::DATE AND at >= '2026-05-28 00:00:00'::TIMESTAMP_LTZ";
        final String items = "SELECT COUNT(*), MIN('2026-06-01 10:00:00 +0300'::TIMESTAMP_TZ), MAX('12:34:56.7'::TIME(1)) FROM seen_";
        final long few = textsRead(items + FEW + casts, "[16, 2026-06-01T10:00+03:00, 12:34:56.700]");
        final long many = textsRead(items + MANY + casts, "[96, 2026-06-01T10:00+03:00, 12:34:56.700]");
        assertEquals(few, many);
    }

    @Test
    public void aTextAColumnHoldsIsConvertedForEachRow() {
        final String filter = " WHERE written::TIMESTAMP_NTZ >= '2026-05-28 00:00:00'::TIMESTAMP_NTZ";
        final long few = textsRead("SELECT COUNT(*) FROM seen_" + FEW + filter, "[16]");
        final long many = textsRead("SELECT COUNT(*) FROM seen_" + MANY + filter, "[96]");
        assertEquals(MANY - FEW, many - few);
    }

    @Test
    public void theSessionOfTheStatementThatRunsIsTheOneRead() {
        final String sql = "SELECT COUNT(*), MAX('2026-06-01 10:00:00'::TIMESTAMP_LTZ), MAX('2026-06-01 10:00:00'::TIMESTAMP)"
            + " FROM seen_" + MANY + " WHERE at >= '2026-05-28 00:00:00 +0300'::TIMESTAMP_LTZ";
        assertEquals("[99, 2026-06-01T10:00Z, 2026-06-01T10:00]", answer(sql));
        run("ALTER SESSION SET TIMEZONE = 'America/Los_Angeles'");
        assertEquals("[106, 2026-06-01T10:00-07:00, 2026-06-01T10:00]", answer(sql));
        run("ALTER SESSION SET TIMESTAMP_TYPE_MAPPING = TIMESTAMP_TZ");
        assertEquals("[106, 2026-06-01T10:00-07:00, 2026-06-01T10:00-07:00]", answer(sql));
        run("ALTER SESSION UNSET TIMESTAMP_TYPE_MAPPING");
        run("ALTER SESSION SET TIMEZONE = 'UTC'");
        assertEquals("[99, 2026-06-01T10:00Z, 2026-06-01T10:00]", answer(sql));

        final String dated = "SELECT COUNT(*) FROM seen_" + MANY + " WHERE at >= '2026-05-28'::DATE";
        assertEquals("[96]", answer(dated));
        run("ALTER SESSION SET DATE_INPUT_FORMAT = 'DD/MM/YYYY'");
        assertEquals("Date '2026-05-28' is not recognized", refusal(dated));
        assertEquals("[96]", answer("SELECT COUNT(*) FROM seen_" + MANY + " WHERE at >= '28/05/2026'::DATE"));
        run("ALTER SESSION UNSET DATE_INPUT_FORMAT");
        assertEquals("[96]", answer(dated));
        assertEquals("Date '28/05/2026' is not recognized",
            refusal("SELECT COUNT(*) FROM seen_" + MANY + " WHERE at >= '28/05/2026'::DATE"));
    }

    @Test
    public void aTextNoReadingTakesIsRefusedWhenARowReachesItsCast() {
        final String unread = "at >= 'nope'::TIMESTAMP_NTZ";
        final String rows = "SELECT COUNT(*) FROM seen_" + MANY + " WHERE ";
        assertEquals("Timestamp 'nope' is not recognized", refusal(rows + unread));
        assertEquals("Timestamp 'nope' is not recognized", refusal(rows + unread), "each time it runs");
        assertEquals("Timestamp 'nope' is not recognized", refusal(rows + "id < 0 OR " + unread));
        assertEquals("Date 'nope' is not recognized", refusal(
            "SELECT COUNT(CASE WHEN id = " + (MANY - 1) + " THEN 'nope'::DATE ELSE '2026-01-01'::DATE END) FROM seen_"
                + MANY));
        assertEquals("Date 'nope' is not recognized", refusal(
            "SELECT COUNT(IFF(s IS NULL, '2026-01-01'::DATE, 'nope'::DATE)) FROM seen_" + MANY));
    }

    @Test
    public void aTextNoReadingTakesIsNotRefusedWhereNoRowReachesItsCast() {
        final String unread = "at >= 'nope'::TIMESTAMP_NTZ";
        assertEquals("[0]", answer("SELECT COUNT(*) FROM seen_none WHERE " + unread));
        assertEquals("", answer("SELECT 'nope'::TIMESTAMP_NTZ FROM seen_none"));
        final String rows = "SELECT COUNT(*) FROM seen_" + MANY + " WHERE ";
        assertEquals("[0]", answer(rows + "1 = 0 AND " + unread));
        assertEquals("[0]", answer(rows + "id < 0 AND " + unread));
        assertEquals("[" + MANY + "]", answer(rows + "id >= 0 OR " + unread));
        assertEquals("[" + MANY + "]", answer(
            "SELECT COUNT(CASE WHEN id < 0 THEN 'nope'::DATE ELSE '2026-01-01'::DATE END) FROM seen_" + MANY));
        assertEquals("[30]", answer(
            "SELECT COUNT(IFF(s IS NULL, '2026-01-01'::DATE, 'nope'::DATE)) FROM seen_" + MANY + " WHERE s IS NULL"));
        assertEquals("[" + MANY + "]", answer("SELECT COUNT(COALESCE(at, 'nope'::TIMESTAMP_NTZ)) FROM seen_" + MANY));
    }

    @Test
    public void eachRowIsHandedTheValueAndAValueIsNotAnotherRows() {
        final List<Row> rows = engine.executeQuery("SELECT '2026-06-01 10:00:00.5'::TIMESTAMP_NTZ(3),"
            + " '2026-06-01 10:00:00 +0300'::TIMESTAMP_TZ, '2026-06-01'::DATE FROM seen_" + FEW).getRows();
        assertEquals(FEW, rows.size());
        for (int column = 0; column < 3; column++) {
            for (int i = 1; i < rows.size(); i++) {
                assertEquals(rows.get(0).getValue(column), rows.get(i).getValue(column));
                assertTrue(rows.get(0).getValue(column) != rows.get(i).getValue(column),
                    "row " + i + " holds a value of its own in column " + column);
            }
        }
    }
}
