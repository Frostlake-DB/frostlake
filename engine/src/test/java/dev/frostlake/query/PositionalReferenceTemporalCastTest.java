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

/**
 * A positional reference under a path and a cast to a date, a time or a timestamp reads the column at its position
 * whatever the column is called: over a derived table, a CTE and a view as over a VALUES clause, whose columns are
 * called as such a reference is. It reads what the column's own name reads there, a stored row's element converted
 * by the rule of stored elements. The answers are the engine's: a positional reference reads the column at its
 * position on the account too, and what these casts of it answer there is taken to be what the name answers.
 */
public class PositionalReferenceTemporalCastTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void storeRows() {
        engine.execute("CREATE OR REPLACE TABLE prtc (id NUMBER, v VARIANT)");
        engine.execute("""
            INSERT INTO prtc SELECT 1, PARSE_JSON('{"d":"2026-01-02","t":"10:11:12","ts":"2026-01-02 03:04:05",
                "n":1767322800}')""");
    }

    @Test
    public void overADerivedTableWhoseColumnHasAnotherName() {
        final String source = " FROM (SELECT PARSE_JSON('{\"TS\":\"2026-01-02 03:04:05\",\"T\":\"10:11:12\"}') AS doc)";
        assertEngineAnswer("2026-01-02T03:04:05", "SELECT $1:\"TS\"::TIMESTAMP_NTZ" + source);
        assertEngineAnswer("2026-01-02", "SELECT $1:\"TS\"::DATE" + source);
        assertEngineAnswer("10:11:12", "SELECT $1:\"T\"::TIME" + source);
        assertEngineAnswer("2026-01-02", "SELECT GET($1, 'TS')::DATE" + source);
        assertEngineAnswer("2026-01-02", "SELECT s.$1:\"TS\"::DATE" + source + " AS s");
        assertEngineAnswer("2026-01-02 03:04:05", "SELECT $1:\"TS\"::VARCHAR" + source);
        // A derived table with no name for its column, and a second column read by its position.
        assertEngineAnswer("2026-01-02", "SELECT $1:\"TS\"::DATE FROM (SELECT PARSE_JSON('{\"TS\":\"2026-01-02\"}'))");
        assertEngineAnswer("2026-01-02", "SELECT $2:\"TS\"::DATE FROM (SELECT 1 AS a, PARSE_JSON('{\"TS\":\"2026-01-02\"}')"
            + " AS doc)");
    }

    @Test
    public void overAValuesClauseACteAndAView() {
        assertEngineAnswer("2026-01-02", "SELECT PARSE_JSON($1):\"TS\"::DATE FROM VALUES ('{\"TS\":\"2026-01-02\"}')");
        assertEngineAnswer("2026-01-02", "WITH c AS (SELECT PARSE_JSON('{\"TS\":\"2026-01-02\"}') AS doc)"
            + " SELECT $1:\"TS\"::DATE FROM c");
        engine.execute("CREATE OR REPLACE VIEW prtc_v AS SELECT v AS doc, id FROM prtc");
        assertEngineAnswer("2026-01-02|10:11:12|2026-01-02T03:04:05",
            "SELECT $1:d::DATE, $1:t::TIME, $1:ts::TIMESTAMP_NTZ FROM prtc_v");
    }

    @Test
    public void overAStoredTableItReadsWhatTheColumnsNameReads() {
        assertEngineAnswer("2026-01-02|10:11:12|2026-01-02T03:04:05",
            "SELECT $2:d::DATE, $2:t::TIME, $2:ts::TIMESTAMP_NTZ FROM prtc");
        assertEngineAnswer("2026-01-02|10:11:12|2026-01-02T03:04:05",
            "SELECT $1:d::DATE, $1:t::TIME, $1:ts::TIMESTAMP_NTZ FROM (SELECT v FROM prtc)");
        // A number a stored row holds converts by the rule of stored elements, read by name or by position.
        final String byName = answer("SELECT v:n::TIMESTAMP_NTZ FROM (SELECT v FROM prtc)");
        assertEngineAnswer(byName, "SELECT $1:n::TIMESTAMP_NTZ FROM (SELECT v FROM prtc)");
        assertEngineAnswer(answer("SELECT v:n::TIMESTAMP_NTZ FROM prtc"), "SELECT $2:n::TIMESTAMP_NTZ FROM prtc");
    }

    @Test
    public void aPositionPastTheColumnsIsStillNoColumn() {
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier '$3'",
            "SELECT $3:\"TS\"::DATE FROM (SELECT 1 AS a, PARSE_JSON('{\"TS\":\"2026-01-02\"}') AS doc)");
    }
}
