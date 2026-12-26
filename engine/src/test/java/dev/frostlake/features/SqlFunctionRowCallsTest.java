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

package dev.frostlake.features;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A SQL function called for each row of a statement answers each call for itself: its arguments' types and values, the
 * overload they choose, a NULL, a refusal and the session as the call finds them are those of the row and the
 * statement, whatever the calls before it settled.
 */
public class SqlFunctionRowCallsTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t(id INT, n NUMBER(10,2), v VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 1.50, 'a'), (2, -2.25, 'B'), (3, NULL, NULL), (4, 0, ''), (5, 100, 'it''s')");
    }

    @Test
    public void eachRowReadsItsOwnArguments() {
        engine.execute("CREATE FUNCTION plus(x NUMBER(10,2)) RETURNS NUMBER(12,2) AS 'x + 1'");
        assertEquals("2.50 ;; -1.25 ;; null ;; 1.00 ;; 101.00", answer("SELECT plus(n) FROM t ORDER BY id"));
        engine.execute("CREATE FUNCTION tag(x VARCHAR, y INT) RETURNS VARCHAR AS $$'<' || x || '>' || y$$");
        assertEquals("<a>1 ;; <B>2 ;; null ;; <>4 ;; <it's>5", answer("SELECT tag(v, id) FROM t ORDER BY id"));
    }

    @Test
    public void aNullArgumentIsReadUnlessTheFunctionIsStrict() {
        engine.execute("CREATE FUNCTION none(x NUMBER) RETURNS INT AS 'IFF(x IS NULL, 0, 1)'");
        engine.execute("CREATE FUNCTION none_strict(x NUMBER) RETURNS INT STRICT AS 'IFF(x IS NULL, 0, 1)'");
        assertEquals("1|1 ;; 1|1 ;; 0|null ;; 1|1 ;; 1|1",
            answer("SELECT none(n), none_strict(n) FROM t ORDER BY id"));
    }

    @Test
    public void aRowsRefusalIsTheStatementsAndTheNextStatementAnswers() {
        engine.execute("CREATE FUNCTION tenth(x INT) RETURNS NUMBER(38,6) AS '10 / x'");
        assertEquals("10.000000 ;; 5.000000", answer("SELECT tenth(id) FROM t WHERE id < 3 ORDER BY id"));
        assertEquals("REFUSED Error in SQL function body: Division by zero",
            answer("SELECT tenth(id - 2) FROM t ORDER BY id"));
        assertEquals("10.000000 ;; 5.000000", answer("SELECT tenth(id) FROM t WHERE id < 3 ORDER BY id"));
    }

    @Test
    public void anOverloadIsChosenByEachCallsArguments() {
        engine.execute("CREATE FUNCTION kind(x NUMBER) RETURNS VARCHAR AS $$'number ' || x$$");
        engine.execute("CREATE FUNCTION kind(x VARCHAR) RETURNS VARCHAR AS $$'text ' || x$$");
        assertEquals("number 1|text a ;; number 2|text B",
            answer("SELECT kind(id), kind(v) FROM t WHERE id < 3 ORDER BY id"));
    }

    @Test
    public void aReplacedFunctionAnswersByItsNewBody() {
        engine.execute("CREATE FUNCTION twice(x INT) RETURNS INT AS 'x * 2'");
        assertEquals("2 ;; 4", answer("SELECT twice(id) FROM t WHERE id < 3 ORDER BY id"));
        engine.execute("CREATE OR REPLACE FUNCTION twice(x INT) RETURNS INT AS 'x + x + 1'");
        assertEquals("3 ;; 5", answer("SELECT twice(id) FROM t WHERE id < 3 ORDER BY id"));
    }

    @Test
    public void aBodyReadsTheTablesOfTheStatement() {
        engine.execute("CREATE FUNCTION upto(x INT) RETURNS INT AS 'SELECT COUNT(*) FROM t WHERE t.id <= x'");
        assertEquals("1 ;; 2 ;; 3 ;; 4 ;; 5", answer("SELECT upto(id) FROM t ORDER BY id"));
        engine.execute("DELETE FROM t WHERE id = 1");
        assertEquals("1 ;; 2 ;; 3 ;; 4", answer("SELECT upto(id) FROM t ORDER BY id"));
    }

    @Test
    public void aSchemasNameInABodyIsTheFunctionsOwn() {
        engine.execute("CREATE SCHEMA other");
        engine.execute("USE SCHEMA test_schema");
        engine.execute("CREATE FUNCTION other.place(x INT) RETURNS VARCHAR AS $$CURRENT_SCHEMA() || x$$");
        assertEquals("OTHER1|TEST_SCHEMA ;; OTHER2|TEST_SCHEMA",
            answer("SELECT other.place(id), CURRENT_SCHEMA() FROM t WHERE id < 3 ORDER BY id"));
    }

    @Test
    public void aFunctionOfAFunctionAnswersEachRow() {
        engine.execute("CREATE FUNCTION inner_one(x INT) RETURNS INT AS 'x + 1'");
        engine.execute("CREATE FUNCTION outer_one(x INT) RETURNS INT AS 'inner_one(x) * inner_one(x + 1)'");
        assertEquals("6 ;; 12 ;; 20 ;; 30 ;; 42", answer("SELECT outer_one(id) FROM t ORDER BY id"));
    }

    @Test
    public void aTypeOfAnArgumentIsTheRowsOwn() {
        engine.execute("CREATE FUNCTION typed(x NUMBER(38,2)) RETURNS VARCHAR AS 'SYSTEM$TYPEOF(x)'");
        final String first = answer("SELECT typed(n) FROM t WHERE id = 1");
        assertEquals(first + " ;; " + first, answer("SELECT typed(n) FROM t WHERE id IN (1, 5) ORDER BY id"));
    }
}
