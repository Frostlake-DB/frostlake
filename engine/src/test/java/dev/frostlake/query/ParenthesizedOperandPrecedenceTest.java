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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One value in parentheses on either side of a comparison, or before IN, is that value: the operators that bind
 * tighter than the comparison apply to it, those after the right parenthesis included, and the looser ones to the
 * comparison. Two values or more are a row. What {@code assertAnswer} holds is live-verified.
 */
public class ParenthesizedOperandPrecedenceTest extends MeasuredCellsTestSupport {

    private static final String ROW_TO_TEXT = "REFUSED SQL compilation error: | invalid type "
        + "[CAST(ROW(1, 2) AS VARCHAR(134217728))] for parameter 'TO_VARCHAR'";

    @Test
    public void aCastAfterTheRightParenthesisIsTheOperandsOwn() {
        assertAnswer("true|BOOLEAN[ROWINDEX]", "SELECT (5) > (3)::INT, SYSTEM$TYPEOF((5) > (3)::INT)");
        assertAnswer("3.00000|VARCHAR(134217728)[LOB]",
            "SELECT (1) + (2)::VARCHAR, SYSTEM$TYPEOF((1) || (2)::NUMBER(5,2))");
        assertAnswer("true|true", "SELECT (100+5) >= (-52.55)::NUMBER(10,2), (1) = (1)::VARCHAR");
        assertEngineAnswer("true", "SELECT (DATE '2024-01-02') > ('2024-01-01')::DATE");
    }

    @Test
    public void tighterOperatorsAfterTheRightParenthesis() {
        assertEngineAnswer("false|true", "SELECT (5) > (3) + 3, (5) > (3) + 1");
        assertEngineAnswer("false|true", "SELECT (5) > (8) - 3, (5) > (8) - 4");
        assertEngineAnswer("false|true", "SELECT (5) = (5) || '1', (51) = (5) || '1'");
        assertEngineAnswer("false|true", "SELECT (5) > (3) * 2, (7) > (3) * 2");
        assertEngineAnswer("true|true", "SELECT (2) = (6) / 3, (1) = (7) % 3");
        assertEngineAnswer("true|true",
            "SELECT (3) < (PARSE_JSON('{\"a\":5}')):a, (5) = (PARSE_JSON('{\"a\":{\"b\":5}}')):a.b");
        assertEngineAnswer("true", "SELECT (4) = (ARRAY_CONSTRUCT(3, 4))[1]");
        assertEngineAnswer("true|false", "SELECT ('b') = ('B') COLLATE 'en-ci', ('b') = ('B')");
    }

    @Test
    public void operatorsBeforeTheLeftParenthesis() {
        assertEngineAnswer("true|false", "SELECT 1 + (5) > (5), 1 + (5) = (5)");
        assertEngineAnswer("true|true", "SELECT 'x' || (5) = ('x5'), - (5) = (-5)");
        assertEngineAnswer("true|true", "SELECT 2 * (5) = (5) * 2, 10 - (5) >= (2) + 3");
        assertEngineAnswer("true", "SELECT (PARSE_JSON('{\"a\":5}')):a > (3)::INT");
    }

    @Test
    public void oneValueBeforeInTakesTheOperatorsBeforeIt() {
        assertEngineAnswer("true|false", "SELECT 1 + (5) IN (6, 2), 1 + (5) NOT IN (6, 2)");
        assertEngineAnswer("true|true", "SELECT 'x' || (5) IN ('x5'), - (5) IN (-5, 1)");
        assertEngineAnswer("true|true", "SELECT 2 * (5) IN (10), 1 + (5) IN ((1), (6))");
        assertEngineAnswer("true|false", "SELECT 1 + (5) IN (SELECT 6), 1 + (5) NOT IN (SELECT 6)");
        assertEngineAnswer("true|true", "SELECT (5) IN (1, 5) = TRUE, (5) IN (5) = TRUE");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 21 unexpected 'IS'.",
            "SELECT (5) IN (1, 2) IS NULL");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 20 unexpected '::'.",
            "SELECT (5) IN (1, 2)::VARCHAR");
    }

    @Test
    public void looserOperatorsReadTheComparison() {
        assertEngineAnswer("true|true|false",
            "SELECT (1) = (2) OR (3) = (3), (1) < (2) + 1 AND (3) = (3), NOT (1) = (1) + 0");
        assertEngineAnswer("true|true", "SELECT (5) > (3) + 1 IN (TRUE), (5) > (3) + 1 BETWEEN FALSE AND TRUE");
        assertEngineAnswer("true|true", "SELECT (5) = (5) = (TRUE), (5) > (3) + 1 = TRUE");
        assertEngineAnswer("true", "SELECT (5) BETWEEN (3) + 1 AND (3) * 2");
    }

    @Test
    public void rowsOfSeveralValuesCompareAsRows() {
        assertEngineAnswer("true|true|true", "SELECT (1, 2) = (1, 2), (1, 2) < (1, 3), (1) = (1)");
        assertEngineAnswer("true|true|true", "SELECT ((1, 2)) = ((1, 2)), (1, 2) = ((1, 2)), ((1, 2)) = (1, 2)");
        assertEngineAnswer("true|true", "SELECT ((1, 2)) IN ((1, 2)), ((1, 2)) IN ((1, 3), (1, 2))");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 14 | Invalid argument types for "
            + "function '=': (ROW(NUMBER(1,0), NUMBER(1,0)), NUMBER(1,0))", "SELECT (1, 2) = (1)");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 11 | Invalid argument types for "
            + "function '=': (NUMBER(1,0), ROW(NUMBER(1,0), NUMBER(1,0)))", "SELECT (1) = (1, 2)");
    }

    @Test
    public void anOperatorAfterARowTakesTheRowAlone() {
        assertAnswer(ROW_TO_TEXT, "SELECT (1, 2) = (1, 2)::VARCHAR");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 23 | Invalid argument types for "
            + "function '+': (ROW(NUMBER(1,0), NUMBER(1,0)), NUMBER(1,0))", "SELECT (1, 2) = (1, 2) + 1");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 23 | Invalid argument types for "
            + "function '||': (ROW(NUMBER(1,0), NUMBER(1,0)), VARCHAR(1))", "SELECT (1, 2) = (1, 2) || 'x'");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 23 | Invalid argument types for "
            + "function 'DIV': (ROW(NUMBER(1,0), NUMBER(1,0)), NUMBER(1,0))", "SELECT (1, 2) = (1, 2) DIV 2");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 23 | Invalid argument types for "
            + "function 'IS NULL': (ROW(NUMBER(1,0), NUMBER(1,0)))", "SELECT (1, 2) = (1, 2) IS NULL");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 22 | Invalid argument types for "
            + "function 'GET': (ROW(NUMBER(1,0), NUMBER(1,0)), VARCHAR(1))", "SELECT (1, 2) = (1, 2):a");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid function 'ROW(1, 2)'",
            "SELECT (1, 2) = (1, 2) OVER ()");
        assertEngineAnswer("REFUSED SQL compilation error: | Invalid function type [=] for window function.",
            "SELECT ((1, 2) = (1, 2)) OVER ()");
    }

    @Test
    public void anOperatorBeforeARowTakesTheRowAlone() {
        final String added = "REFUSED SQL compilation error: error line 1 at position 9 | Invalid argument types for "
            + "function '+': (NUMBER(1,0), ROW(NUMBER(1,0), NUMBER(1,0)))";
        assertAnswer(added, "SELECT 1 + (1, 2) = (1, 2)");
        assertEngineAnswer(added, "SELECT 1 + (1, 2) = 3");
        assertEngineAnswer(added, "SELECT 1 + (1, 2) IN ((1, 2))");
        assertEngineAnswer(added, "SELECT 1 + (1, 2) NOT IN (1, 2)");
        assertEngineAnswer(added, "SELECT 1 + (1, 2) IN (SELECT 1, 2)");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 7 | Invalid argument types for "
            + "function 'NEGATE': (ROW(NUMBER(1,0), NUMBER(1,0)))", "SELECT - (1, 2) = (1, 2)");
    }

    @Test
    public void comparisonsOfRowsAreReadFromTheLeft() {
        final String compared = "REFUSED SQL compilation error: error line 1 at position 12 | Invalid argument types "
            + "for function '=': (BOOLEAN, ROW(NUMBER(1,0), NUMBER(1,0)))";
        assertEngineAnswer(compared, "SELECT TRUE = (1, 2) = (1, 2)");
        assertEngineAnswer(compared, "SELECT TRUE = (1, 2) IN ((1, 2))");
        assertEngineAnswer(compared, "SELECT TRUE = (1, 2) IN (SELECT 1, 2)");
        assertEngineAnswer("true|true", "SELECT (1, 2) = (1, 2) = TRUE, ((1, 2)) = (1, 2) = TRUE");
        assertEngineAnswer("true|true", "SELECT TRUE = ((1, 2) = (1, 2)), ((1, 2)) = (1, 2) IN (TRUE, FALSE)");
        assertEngineAnswer("false|true", "SELECT (1, 2) IS DISTINCT FROM (1, 2) = TRUE, "
            + "(1, 2) IS DISTINCT FROM (1, 2) IN (FALSE)");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 14 | Invalid argument types for "
            + "function '=': (ROW(NUMBER(1,0), NUMBER(1,0)), BOOLEAN)",
            "SELECT (1, 2) = (1, 2) IS DISTINCT FROM (1, 2)");
    }

    @Test
    public void everyClauseRefusesTheOperatorOverARow() {
        final String from = " FROM VALUES (1, 2) t(a, b) ";
        assertEngineAnswer(ROW_TO_TEXT, "SELECT a" + from + "WHERE (a, b) = (1, 2)::VARCHAR");
        assertEngineAnswer(ROW_TO_TEXT, "SELECT a" + from + "ORDER BY (a, b) = (1, 2)::VARCHAR");
        assertEngineAnswer(ROW_TO_TEXT, "SELECT CASE WHEN FALSE THEN (1, 2) = (1, 2)::VARCHAR ELSE TRUE END");
        assertEngineAnswer(ROW_TO_TEXT, "CREATE OR REPLACE VIEW rows_as_text AS SELECT (1, 2) = (1, 2)::VARCHAR AS x");
        assertEngineAnswer("1", "SELECT a" + from + "WHERE (a, b) = (1, 2) AND (a, b) IN ((1, 2))");
    }

    @Test
    public void everyClauseReadsTheSamePrecedence() {
        engine.execute("CREATE OR REPLACE TABLE pop (a INT, b INT)");
        engine.execute("INSERT INTO pop VALUES (1, 2), (5, 2), (3, 2)");
        assertEngineAnswer("5", "SELECT a FROM pop WHERE (a) > (b) + 1");
        assertEngineAnswer("5", "SELECT a FROM pop WHERE (a + 0) > (b * 2) - 1");
        assertEngineAnswer("1|5 ;; 3|5",
            "SELECT l.a, r.a FROM pop l JOIN pop r ON (r.a) > (l.a) + 1 AND (r.a) = (5) ORDER BY 1");
        assertEngineAnswer("1|low ;; 3|low ;; 5|high",
            "SELECT a, CASE WHEN (a) > (b) + 1 THEN 'high' ELSE 'low' END FROM pop ORDER BY a");
        assertEngineAnswer("2|5", "SELECT b, MAX(a) FROM pop GROUP BY b HAVING (MAX(a)) > (b) + 2");
        assertEngineAnswer("5", "SELECT a FROM pop QUALIFY (ROW_NUMBER() OVER (ORDER BY a)) > (b) * 1");
        assertEngineAnswer("5", "SELECT a FROM pop p WHERE (a) > (SELECT MAX(b) FROM pop) + 1");
    }

    @Test
    public void aJoinPlansTheComparisonAsWithoutParentheses() {
        engine.execute("CREATE OR REPLACE TABLE pop (a INT, b INT)");
        engine.execute("INSERT INTO pop VALUES (1, 2), (5, 2), (3, 2)");
        final String bare = answer("EXPLAIN USING TEXT SELECT l.a FROM pop l JOIN pop r ON l.a = r.b");
        assertTrue(bare.contains("InnerJoin  joinKey: "), bare);
        assertEquals(bare, answer("EXPLAIN USING TEXT SELECT l.a FROM pop l JOIN pop r ON (l.a) = (r.b)"));
    }

    @Test
    public void aBlockAndAPolicyReadIt() {
        engine.execute("CREATE OR REPLACE TABLE pop (a INT, b INT)");
        engine.execute("INSERT INTO pop VALUES (1, 2), (5, 2), (3, 2)");
        assertEngineAnswer("greater", """
            BEGIN
              LET x INT := 5;
              LET y INT := 3;
              IF ((x) > (y) + 1) THEN
                RETURN 'greater';
              END IF;
              RETURN 'not';
            END""");
        engine.execute("CREATE OR REPLACE ROW ACCESS POLICY pop_rows AS (n INT) RETURNS BOOLEAN -> (n) > (2) + 1");
        engine.execute("ALTER TABLE pop ADD ROW ACCESS POLICY pop_rows ON (a)");
        assertEngineAnswer("5", "SELECT a FROM pop");
    }
}
