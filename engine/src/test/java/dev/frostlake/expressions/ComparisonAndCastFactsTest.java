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
import dev.frostlake.executor.expressions.ExpressionEvaluatorVisitor;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a comparison or a cast settles of its node alone - whether the cast's source may be cast at all, the
 * collation two texts compare under, whether a side is a UUID, whether a side is compared as it was read - is
 * asked once for the node and not again for each row: a statement asks the same number of such questions over a
 * table three times the size. What a row decides is decided for each row as before: a value that cannot be
 * compared or cast is refused when a row reaches it and not otherwise, the same text follows the types of the
 * table it is run over, a subquery compares under the collation of the row around it, and a lambda's parameter is
 * typed by each call.
 *
 * <p>The engine is the test's own and runs each statement on the test's thread, which is the thread whose
 * questions are counted.
 */
public class ComparisonAndCastFactsTest {

    private static final int FEW = 40;

    private static final int MANY = 120;

    private DatabaseEngine engine;

    @BeforeEach
    public void createTheTables() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE node_db");
        run("USE DATABASE node_db");
        run("CREATE SCHEMA node_schema");
        run("USE SCHEMA node_schema");
        fill("few", FEW);
        fill("many", MANY);
    }

    @AfterEach
    public void shutTheEngineDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    /** The words a statement is refused in, whether the engine answers them or raises them. */
    private String refusalOf(final String sql) {
        try {
            final ExecutionResult result = engine.execute(sql);
            assertTrue(!result.isSuccess(), sql + " was answered");
            return result.getErrorMessage();
        } catch (final RuntimeException refused) {
            return refused.getMessage();
        }
    }

    /** A query's rows, cells joined by a comma and rows by a bar. */
    private String answer(final String sql) {
        final StringBuilder rows = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            final StringBuilder cells = new StringBuilder();
            for (final Object value : row.getValues()) {
                cells.append(cells.length() > 0 ? ", " : "").append(value);
            }
            rows.append(rows.length() > 0 ? " | " : "").append(cells);
        }
        return rows.toString();
    }

    /**
     * A table of {@code rows} rows: a number, a text, a text compared without regard to case, a timestamp, a FLOAT,
     * a VARIANT holding a number and a timestamp as text, and a text that spells a number in its first six rows.
     */
    private void fill(final String suffix, final int rows) {
        run("CREATE TABLE rows_" + suffix + " (id INT, tag VARCHAR, name VARCHAR COLLATE 'en-ci', at TIMESTAMP_NTZ,"
            + " ratio FLOAT, v VARIANT, txt VARCHAR)");
        run("INSERT INTO rows_" + suffix + " SELECT SEQ4(), 'one', IFF(MOD(SEQ4(), 2) = 0, 'ONE', 'one'),"
            + " DATEADD(hour, SEQ4() * 7, '2026-01-01 00:00:00'::TIMESTAMP_NTZ), 1.5,"
            + " PARSE_JSON('{\"n\": ' || SEQ4() || ', \"at\": \"2026-01-01 00:00:00\"}'),"
            + " IFF(SEQ4() < 6, SEQ4()::VARCHAR, 'x' || SEQ4()) FROM TABLE(GENERATOR(ROWCOUNT => " + rows + "))");
    }

    /** Asserts a statement's answer over each table, and that it asks its nodes the same over both. */
    private void assertAskedOnce(final String statement, final String overFew, final String overMany) {
        final long start = ExpressionEvaluatorVisitor.nodeQuestionsAsked();
        assertEquals(overFew, answer(String.format(statement, "rows_few", "rows_few")), statement);
        final long few = ExpressionEvaluatorVisitor.nodeQuestionsAsked() - start;
        assertEquals(overMany, answer(String.format(statement, "rows_many", "rows_many")), statement);
        final long many = ExpressionEvaluatorVisitor.nodeQuestionsAsked() - start - few;
        assertTrue(few > 0, "nothing was asked by " + statement);
        assertEquals(few, many, "questions asked of its nodes over three times the rows by " + statement);
    }

    @Test
    public void aFilterAsksItsNodesOnceHoweverManyRowsItTests() {
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE id < 30", "30", "30");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE tag = 'one'", "40", "120");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE name = 'One' AND 'oNe' = name AND name <> tag || 'x'", "40", "120");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE at > '2026-01-05 00:00:00'::TIMESTAMP_NTZ", "26", "106");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE at > CAST('2026-01-05 00:00:00.000' AS TIMESTAMP_NTZ)"
            + " - INTERVAL '1 DAY'", "29", "109");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE ratio::NUMBER(9,2) > 1", "40", "120");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE v:n::INT > 3", "36", "116");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE v:at::TIMESTAMP_NTZ >= '2026-01-01'::TIMESTAMP_NTZ", "40", "120");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE id < 30 AND (tag = 'one' OR ratio IS NULL) AND name <> 'two'",
            "30", "30");
    }

    @Test
    public void aJoinAndASelectListAskTheirNodesOnce() {
        assertAskedOnce("SELECT COUNT(*) FROM %s a JOIN %s b ON a.id = b.id AND a.tag = b.tag AND a.name = b.tag",
            "40", "120");
        assertAskedOnce("SELECT COUNT(*), COUNT_IF(id > 3), COUNT_IF(name = tag), SUM(ratio::NUMBER(9,2)),"
            + " MAX(id::VARCHAR), COUNT(v:n::INT) FROM %s", "40, 36, 40, 60.00, 9, 40", "120, 116, 120, 180.00, 99, 120");
    }

    @Test
    public void aValueARowCannotCompareOrCastIsRefusedWhenARowReachesIt() {
        assertEquals("6", answer("SELECT COUNT(*) FROM rows_many WHERE id < 6 AND txt = id"));
        assertEquals("6", answer("SELECT COUNT(*) FROM rows_many WHERE txt = id AND id < 6"));
        assertEquals("Numeric value 'x6' is not recognized", refusalOf("SELECT COUNT(*) FROM rows_many WHERE txt = id"));
        assertEquals("6", answer("SELECT COUNT(txt::INT) FROM rows_many WHERE id < 6"));
        assertEquals("Numeric value 'x6' is not recognized", refusalOf("SELECT COUNT(txt::INT) FROM rows_many"));
        assertEquals("15", answer("SELECT SUM(IFF(id < 6, txt::INT, 0)) FROM rows_many"));
        run("CREATE TABLE rows_none LIKE rows_many");
        assertEquals("0", answer("SELECT COUNT(txt::INT) FROM rows_none"));
        assertEquals("0", answer("SELECT COUNT(*) FROM rows_none WHERE txt = id"));
    }

    @Test
    public void aCastItsSourceNeverTakesIsRefusedForItsFirstRowAndEveryStatement() {
        final String refusal = "SQL compilation error:\ninvalid type [CAST(ROWS_MANY.AT AS NUMBER(38,0))] for parameter"
            + " 'TO_NUMBER'";
        assertEquals(refusal, refusalOf("SELECT COUNT(at::NUMBER) FROM rows_many"));
        assertEquals(refusal, refusalOf("SELECT COUNT(at::NUMBER) FROM rows_many"));
        assertEquals(refusal, refusalOf("SELECT id, at::NUMBER FROM rows_many WHERE id > 100"));
        assertEquals("SQL compilation error:\nFunction TRY_CAST cannot be used with arguments of types FLOAT and"
            + " NUMBER(38,0)", refusalOf("SELECT COUNT(TRY_CAST(ratio AS INT)) FROM rows_many"));
    }

    @Test
    public void theSameTextFollowsTheTypesOfTheTableItIsRunOver() {
        final String counted = "SELECT COUNT(*) FROM shaped WHERE c = 'a'";
        run("CREATE TABLE shaped (c VARCHAR)");
        run("INSERT INTO shaped VALUES ('a'), ('A'), ('b')");
        assertEquals("1", answer(counted));
        run("CREATE OR REPLACE TABLE shaped (c VARCHAR COLLATE 'en-ci')");
        run("INSERT INTO shaped VALUES ('a'), ('A'), ('b')");
        assertEquals("2", answer(counted));
        run("CREATE OR REPLACE TABLE shaped (c VARIANT)");
        run("INSERT INTO shaped SELECT PARSE_JSON(column1) FROM VALUES ('\"a\"'), ('\"A\"'), ('\"b\"')");
        assertEquals("1", answer(counted));
        run("CREATE OR REPLACE TABLE shaped (c VARCHAR)");
        run("INSERT INTO shaped VALUES ('a'), ('A'), ('a')");
        assertEquals("2", answer(counted));
    }

    @Test
    public void aSubqueryComparesUnderTheCollationOfTheRowAroundIt() {
        run("CREATE TABLE around (id INT, s VARCHAR COLLATE 'en-ci', plain VARCHAR)");
        run("CREATE TABLE inside (s VARCHAR)");
        run("INSERT INTO around VALUES (1, 'abc', 'abc'), (2, 'X', 'X'), (3, 'q', 'q')");
        run("INSERT INTO inside VALUES ('abc'), ('ABC'), ('x')");
        assertEquals("1, 2, 1 | 2, 1, 0 | 3, 0, 0", answer("SELECT o.id, (SELECT COUNT(*) FROM inside i WHERE i.s = o.s),"
            + " (SELECT COUNT(*) FROM inside i WHERE i.s = o.plain) FROM around o ORDER BY o.id"));
        assertEquals("1 | 2", answer("SELECT o.id FROM around o WHERE EXISTS (SELECT 1 FROM inside i WHERE i.s = o.s)"
            + " ORDER BY 1"));
    }

    @Test
    public void aLambdasParameterIsTypedByEachCall() {
        run("CREATE TABLE lists (id INT, a ARRAY)");
        run("INSERT INTO lists SELECT 1, ARRAY_CONSTRUCT(1, 7, 2.5) UNION ALL SELECT 2, ARRAY_CONSTRUCT('7', 'x', '2.5')"
            + " UNION ALL SELECT 3, ARRAY_CONSTRUCT(TRUE, 7, 'b')");
        assertEquals("1, [\"1\",\"7\",\"2.5\"], [7] | 2, [\"7\",\"x\",\"2.5\"], [\"7\"] | 3, [\"true\",\"7\",\"b\"], [7]",
            answer("SELECT id, TRANSFORM(a, x -> x::VARCHAR), FILTER(a, x -> x::VARCHAR = '7') FROM lists ORDER BY id"));
        assertEquals("1, [] | 2, [\"b\"] | 3, []", answer("SELECT id, FILTER(ARRAY_CONSTRUCT('a', 'b', 'c'),"
            + " x -> x = IFF(id = 2, 'b', 'B')) FROM lists ORDER BY id"));
        assertEquals("Failed to cast variant value \"x\" to FIXED",
            refusalOf("SELECT TRANSFORM(a, x -> x::INT) FROM lists WHERE id = 2"));
    }
}
