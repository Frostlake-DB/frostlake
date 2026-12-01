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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The types of what a match tells of itself: MATCH_NUMBER() and MATCH_SEQUENCE_NUMBER() are NUMBER(18,0) and
 * CLASSIFIER() a text to every expression that reads the measure - an aggregate, arithmetic, a subquery, a CTE -
 * over a table with no row as over one with rows, so a SQL function that answers a number from such a measure is
 * created, and one whose declared type the measure does not answer is refused 90207 (all live-verified).
 */
public class MatchRecognizeMeasureTypeTest extends MeasuredCellsTestSupport {

    private static final String MATCHED = "rc_t MATCH_RECOGNIZE (ORDER BY k MEASURES MATCH_NUMBER() AS m, "
        + "MATCH_SEQUENCE_NUMBER() AS s, CLASSIFIER() AS c, SUM(v) AS sv ALL ROWS PER MATCH PATTERN (a b) "
        + "DEFINE b AS v > LAG(v))";

    @BeforeEach
    public void createTable() {
        engine.execute("CREATE OR REPLACE TABLE rc_t (k INT, v INT)");
    }

    /** The name and type of each column of a table, as DESCRIBE TABLE tells them. */
    private String described(final String table) {
        final StringBuilder out = new StringBuilder();
        for (final String row : answer("DESCRIBE TABLE " + table).split(" ;; ")) {
            final String[] cells = row.split("\\|");
            out.append(out.length() == 0 ? "" : " ; ").append(cells[0]).append(' ').append(cells[1]);
        }
        return out.toString();
    }

    @Test
    public void expressionsOverAMeasureTakeItsType() {
        engine.execute("CREATE OR REPLACE TABLE rc_2 AS SELECT MAX(m) m, MIN(s) s, MAX(c) c, MAX(sv) sv, SUM(m) sm, "
            + "MAX(k) mk, AVG(m) am, COUNT(m) cm, ANY_VALUE(m) av FROM " + MATCHED);
        assertAnswerOf("M NUMBER(18,0) ; S NUMBER(18,0) ; C VARCHAR(16777216) ; SV NUMBER(38,0) ; SM NUMBER(30,0) ; "
            + "MK NUMBER(38,0) ; AM NUMBER(36,6) ; CM NUMBER(18,0) ; AV NUMBER(18,0)", "rc_2");
        engine.execute("CREATE OR REPLACE TABLE rc_3 AS SELECT m + 1 m1, COALESCE(m, 0) cm, m::VARCHAR mv, "
            + "IFF(m > 1, m, s) i FROM " + MATCHED);
        assertAnswerOf("M1 NUMBER(19,0) ; CM NUMBER(18,0) ; MV VARCHAR(16777216) ; I NUMBER(18,0)", "rc_3");
        engine.execute("CREATE OR REPLACE TABLE rc_4 AS SELECT MAX(m) m FROM (SELECT m FROM " + MATCHED + ")");
        assertAnswerOf("M NUMBER(18,0)", "rc_4");
        engine.execute("CREATE OR REPLACE TABLE rc_5 AS WITH q AS (SELECT * FROM " + MATCHED
            + ") SELECT MAX(m) m, MAX(sv) sv FROM q");
        assertAnswerOf("M NUMBER(18,0) ; SV NUMBER(38,0)", "rc_5");
    }

    private void assertAnswerOf(final String expected, final String table) {
        assertEquals(expected, described(table), table);
    }

    @Test
    public void aSqlFunctionAnswersANumberFromAMeasure() {
        engine.execute("INSERT INTO rc_t VALUES (1, 1), (2, 2), (3, 1), (4, 5)");
        engine.execute("CREATE OR REPLACE FUNCTION rcf1() RETURNS INT AS 'SELECT MAX(m) FROM rc_t MATCH_RECOGNIZE "
            + "(ORDER BY k MEASURES MATCH_NUMBER() AS m ONE ROW PER MATCH PATTERN (a b) DEFINE b AS v > LAG(v))'");
        assertAnswer("2", "SELECT rcf1()");
        engine.execute("CREATE OR REPLACE FUNCTION rcf6() RETURNS INT AS 'SELECT MAX(s) FROM rc_t MATCH_RECOGNIZE "
            + "(ORDER BY k MEASURES FIRST(v) AS m, MATCH_SEQUENCE_NUMBER() AS s ALL ROWS PER MATCH PATTERN (a b) "
            + "DEFINE b AS v > LAG(v))'");
        assertAnswer("2", "SELECT rcf6()");
        engine.execute("CREATE OR REPLACE FUNCTION rcf2() RETURNS VARCHAR AS 'SELECT MAX(m) FROM rc_t MATCH_RECOGNIZE "
            + "(ORDER BY k MEASURES CLASSIFIER() AS m ALL ROWS PER MATCH PATTERN (a b) DEFINE b AS v > LAG(v))'");
        assertAnswer("B", "SELECT rcf2()");
    }

    @Test
    public void aMeasureOfAnotherTypeThanDeclaredIsRefused() {
        assertAnswer("REFUSED Declared return type 'NUMBER(38,0)' is incompatible with actual return type "
                + "'VARCHAR(134217728)'",
            "CREATE OR REPLACE FUNCTION rcf3() RETURNS INT AS 'SELECT MAX(m) FROM rc_t MATCH_RECOGNIZE (ORDER BY k "
                + "MEASURES CLASSIFIER() AS m ONE ROW PER MATCH PATTERN (a b) DEFINE b AS v > LAG(v))'");
        assertAnswer("REFUSED Declared return type 'DATE' is incompatible with actual return type 'NUMBER(38,0)'",
            "CREATE OR REPLACE FUNCTION rcf5() RETURNS DATE AS 'SELECT MAX(m) FROM rc_t MATCH_RECOGNIZE (ORDER BY k "
                + "MEASURES FIRST(v) AS m ONE ROW PER MATCH PATTERN (a b) DEFINE b AS v > LAG(v))'");
        assertAnswer("REFUSED Declared return type 'FLOAT' is incompatible with actual return type 'NUMBER(38,3)'",
            "CREATE OR REPLACE FUNCTION rcf8() RETURNS FLOAT AS 'SELECT MAX(m) FROM rc_t MATCH_RECOGNIZE (ORDER BY k "
                + "MEASURES AVG(v) AS m ONE ROW PER MATCH PATTERN (a b) DEFINE b AS v > LAG(v))'");
    }
}
