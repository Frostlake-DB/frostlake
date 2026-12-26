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

package dev.frostlake.functions;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * The infix DIV is the call DIV(x, y): NULL where a side is NULL, and refused as an unsupported feature otherwise,
 * once the statement has compiled. DIV stays a name everywhere else.
 */
public class DivOperatorTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t (a INT, b INT)");
        engine.execute("INSERT INTO t VALUES (10, 3), (NULL, 1)");
    }

    @Test
    public void theOperatorIsAnUnsupportedFeature() {
        assertCells(new String[][] {
            {"SELECT 10 DIV 3",
                "REFUSED Unsupported feature 'DIV'."},
            {"SELECT a DIV 3 FROM t",
                "REFUSED Unsupported feature 'DIV'."},
            {"SELECT NULL DIV 3",
                "null"},
            {"SELECT 3 DIV NULL",
                "null"},
        });
    }

    @Test
    public void aViewKeepsTheOperatorAndItsReaderIsRefused() {
        assertCells(new String[][] {
            {"CREATE VIEW dv AS SELECT a DIV 3 AS x FROM t",
                "View DV successfully created.", ENGINE_ONLY},
            {"SELECT * FROM dv",
                "REFUSED Unsupported feature 'DIV'."},
        });
    }

    @Test
    public void itIsJudgedAsTheCallIs() {
        assertCells(new String[][] {
            {"SELECT a DIV b FROM t WHERE FALSE",
                "REFUSED Unsupported feature 'DIV'.", ENGINE_ONLY},
            {"SELECT nosuch DIV 3 FROM t",
                "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier "
                + "'NOSUCH'", ENGINE_ONLY},
            {"SELECT 1 + NULL DIV 3 * 2",
                "null", ENGINE_ONLY},
            {"SELECT 10 DIV (3)",
                "REFUSED Unsupported feature 'DIV'.", ENGINE_ONLY},
            {"SELECT 10 DIV -3",
                "REFUSED Unsupported feature 'DIV'.", ENGINE_ONLY},
            {"SELECT 'a' IS NULL DIV 3",
                "REFUSED SQL compilation error: | syntax error line 1 at position 19 unexpected "
                + "'DIV'.", ENGINE_ONLY},
            {"SELECT 1 DIV 3 4",
                "REFUSED SQL compilation error: | syntax error line 1 at position 15 unexpected "
                + "'4'.", ENGINE_ONLY},
            {"EXPLAIN SELECT 10 DIV 3",
                "REFUSED Unsupported feature 'DIV'.", ENGINE_ONLY},
            {"INSERT INTO t SELECT 1 DIV 2, 3",
                "REFUSED Unsupported feature 'DIV'.", ENGINE_ONLY},
        });
    }

    @Test
    public void divIsAName() {
        assertCells(new String[][] {
            {"SELECT 1 AS div",
                "1"},
            {"SELECT a div FROM t ORDER BY b",
                "null ;; 10"},
            {"SELECT div.a FROM t div WHERE div.b = 3",
                "10"},
            {"SELECT * FROM VALUES (1) div (div)",
                "1"},
            {"CREATE TABLE div (div INT)",
                "Table DIV successfully created.", ENGINE_ONLY},
            {"INSERT INTO div (div) VALUES (4)",
                "1", ENGINE_ONLY},
            {"SELECT div FROM div",
                "4"},
            {"SELECT div.div div FROM div",
                "4"},
            {"WITH div AS (SELECT 5 div) SELECT div FROM div",
                "5", ENGINE_ONLY},
            {"SELECT div DIV NULL FROM div",
                "null", ENGINE_ONLY},
            {"SELECT PARSE_JSON('{\"div\":1}'):div",
                "1", ENGINE_ONLY},
            {"EXECUTE IMMEDIATE 'DECLARE div INT DEFAULT 4; BEGIN FOR i IN 1 TO 2 DO div := div + 1; END FOR; "
                + "RETURN div; END'",
                "6", ENGINE_ONLY},
            {"SELECT 1 DIV",
                "1", ENGINE_ONLY},
        });
    }

    @Test
    public void itStandsBesideAdditionsAsAnUnsupportedFeatureDoes() {
        assertCells(new String[][] {
            {"SELECT NULL DIV 2 + 1 AS a",
                "null"},
            {"SELECT 1 + NULL DIV 2 AS a",
                "null"},
            {"SELECT 7 DIV 2 + 1 AS a",
                "REFUSED Unsupported feature 'DIV'."},
        });
    }
}
