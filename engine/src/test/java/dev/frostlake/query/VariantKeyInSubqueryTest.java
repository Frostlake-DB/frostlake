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

/**
 * A correlated equality of two VARIANTs keys a number by its exact value, so an integer meets no double it rounds to
 * there, though the operator finds the two equal.
 */
public class VariantKeyInSubqueryTest extends MeasuredCellsTestSupport {

    @Test
    public void integerAndDouble() {
        engine.execute("CREATE OR REPLACE TABLE ja (v VARIANT)");
        engine.execute("INSERT INTO ja SELECT PARSE_JSON('12345678901234567890')");
        engine.execute("CREATE OR REPLACE TABLE jb (v VARIANT)");
        engine.execute("INSERT INTO jb SELECT PARSE_JSON('1.2345678901234567e19')");
        assertCells(new String[][] {
            {"SELECT (SELECT COUNT(*) FROM jb WHERE jb.v = ja.v) FROM ja", "0"},
            {"SELECT COUNT(*) FROM ja WHERE EXISTS (SELECT 1 FROM jb WHERE jb.v = ja.v)", "0"},
            {"SELECT ja.v = jb.v FROM ja, jb", "true"},
            {"SELECT (SELECT COUNT(*) FROM ja AS b WHERE b.v = ja.v) FROM ja", "1", ENGINE_ONLY},
        });
    }

    @Test
    public void anInlineJoinOfOneRowEach() {
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM (SELECT PARSE_JSON('12345678901234567890') v) ja "
                + "JOIN (SELECT PARSE_JSON('1.2345678901234567e19') v) jb ON ja.v = jb.v", "1"},
        });
    }

    @Test
    public void aJoinWhoseOtherArmTheStatisticsRuleOut() {
        engine.execute("CREATE OR REPLACE TABLE ja (v VARIANT, n INT)");
        engine.execute("CREATE OR REPLACE TABLE jb (v VARIANT, n INT)");
        engine.execute("INSERT INTO ja SELECT PARSE_JSON('12345678901234567890'), 1");
        engine.execute("INSERT INTO jb SELECT PARSE_JSON('1.2345678901234567e19'), 1");
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM ja, jb WHERE ja.v = jb.v OR ja.n = 99",
                "0"},
            {"SELECT COUNT(*) FROM ja, jb WHERE ja.v = jb.v OR ja.n = jb.n + 1",
                "0"},
            {"SELECT COUNT(*) FROM ja, jb WHERE ja.v = jb.v OR ja.n = 1",
                "1"},
            {"SELECT COUNT(*) FROM ja, jb WHERE ja.v = jb.v OR ja.n + jb.n = 5",
                "0"},
            {"SELECT COUNT(jb.v) FROM ja LEFT JOIN (SELECT PARSE_JSON('1.2345678901234567e19') v) jb ON ja.v = jb.v",
                "0"},
        });
    }

    @Test
    public void aJoinOnAVariantCastToFloat() {
        engine.execute("CREATE OR REPLACE TABLE ja (v VARIANT, n INT)");
        engine.execute("CREATE OR REPLACE TABLE jb (v VARIANT, n INT)");
        engine.execute("INSERT INTO ja SELECT PARSE_JSON('12345678901234567890'), 1");
        engine.execute("INSERT INTO jb SELECT PARSE_JSON('1.2345678901234567e19'), 1");
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM ja JOIN jb ON ja.v = jb.v::FLOAT",
                "0"},
            {"SELECT COUNT(*) FROM ja JOIN jb ON jb.v::FLOAT = ja.v",
                "0", ENGINE_ONLY},
        });
    }

    @Test
    public void aTableBesideAnInlineRow() {
        engine.execute("CREATE OR REPLACE TABLE ja (v VARIANT, n INT)");
        engine.execute("CREATE OR REPLACE TABLE jb (v VARIANT, n INT)");
        engine.execute("INSERT INTO ja SELECT PARSE_JSON('12345678901234567890'), 1");
        engine.execute("INSERT INTO jb SELECT PARSE_JSON('1.2345678901234567e19'), 1");
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM ja JOIN (SELECT PARSE_JSON('1.2345678901234567e19') v) jb ON "
                + "ja.v = jb.v",
                "1"},
        });
    }
}
