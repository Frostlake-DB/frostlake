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
 * The constant arithmetic of a set operation's operands: an operand's product its type cannot hold is refused while
 * the statement compiles only where every operand writes the column as the one same item, or where it is the first
 * operand of a chain of EXCEPT, MINUS and INTERSECT whose column is an exact NUMBER. Any other operand's product is
 * coerced to the operation's type and waits for a row, so with none the statement answers. A tree around a
 * relation-less scalar subquery folds through it, and a conversion consumes a tree its type holds. Every answer is
 * live-verified.
 */
public class SetOperandConstantFoldTest extends MeasuredCellsTestSupport {

    private static final String PRODUCT = "1e17::NUMBER(38,3) * 1e17::NUMBER(38,3)";

    private static final String REFUSED = "REFUSED Numeric value '10000000000000000000000000000000000' is not "
        + "recognized";

    private void table() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
    }

    @Test
    public void anOperandCoercedByTheOperationIsNotFolded() {
        table();
        assertCells(new String[][] {
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1", "1.000000"},
            {"SELECT " + PRODUCT + " WHERE 1 = 0 UNION ALL SELECT 1", "1.000000"},
            {"SELECT " + PRODUCT + " AS a FROM p WHERE id = 99 UNION ALL BY NAME SELECT 1 AS a", "1.000000"},
            {"SELECT " + PRODUCT + ", 1 FROM p WHERE id = 99 UNION ALL SELECT 1, 2", "1.000000|2"},
            {"SELECT * FROM (SELECT " + PRODUCT + " FROM p WHERE id = 99) UNION ALL SELECT 1", "1.000000"},
            {"SELECT (SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1)", "1.000000"},
            {"(SELECT " + PRODUCT + " FROM p WHERE id = 99) UNION ALL SELECT 1", "1.000000"},
            {"SELECT -" + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1", "1.000000"},
            {"SELECT " + PRODUCT + " + 1 FROM p WHERE id = 99 UNION ALL SELECT 1", "1.000000"},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 UNION ALL SELECT 1::NUMBER(38,6)", "1.000000"},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 UNION ALL SELECT 1.5::NUMBER(38,6)", "1.500000"},
        });
    }

    @Test
    public void operandsOfAnotherItemOfTheSameTypeAreNotFolded() {
        table();
        assertCells(new String[][] {
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1::NUMBER(38,6) FROM p WHERE id = 99", ""},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 2e17::NUMBER(38,3) * 1e17::NUMBER(38,3) "
                + "FROM p WHERE id = 99", ""},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1::NUMBER(38,3) * 1::NUMBER(38,3)",
                "1.000000"},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1::NUMBER(37,6)", "1.000000"},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT NULL", "null"},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1.5::FLOAT", "1.5"},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT " + PRODUCT + " FROM p WHERE id = 99 "
                + "UNION ALL SELECT 1", "1.000000"},
            {"SELECT SYSTEM$TYPEOF(x) FROM (SELECT " + PRODUCT + " AS x FROM p WHERE id = 99 UNION ALL "
                + "SELECT 1::NUMBER(38,6))", "NUMBER(38,6)[SB16]"},
        });
    }

    @Test
    public void operandsOfOneItemAreFolded() {
        table();
        assertCells(new String[][] {
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT " + PRODUCT + " FROM p WHERE id = 99",
                REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION SELECT " + PRODUCT + " FROM p WHERE id = 99", REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 INTERSECT SELECT " + PRODUCT + " FROM p WHERE id = 99",
                REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 EXCEPT SELECT " + PRODUCT + " FROM p WHERE id = 99",
                REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1e17::NUMBER(38,3)*1e17::NUMBER(38,3) "
                + "FROM p WHERE id = 99", REFUSED},
            {"SELECT " + PRODUCT + ", 1 FROM p WHERE id = 99 UNION ALL SELECT " + PRODUCT + ", 'a' FROM p "
                + "WHERE id = 99", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 UNION ALL SELECT (SELECT " + PRODUCT + ") "
                + "FROM p WHERE id = 99", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 UNION ALL SELECT (SELECT " + PRODUCT + ")",
                REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 1 UNION ALL SELECT 1", REFUSED},
        });
    }

    @Test
    public void theFirstOperandOfASubtractionOrIntersectionIsFolded() {
        table();
        assertCells(new String[][] {
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 INTERSECT SELECT 1", REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 MINUS SELECT 1", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 EXCEPT SELECT 1", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 INTERSECT SELECT 1", REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 EXCEPT SELECT 'a'", REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 EXCEPT SELECT NULL", REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 EXCEPT SELECT 1.5", REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 EXCEPT SELECT k FROM p", REFUSED},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 EXCEPT SELECT 1 EXCEPT SELECT 2", REFUSED},
            {"(SELECT " + PRODUCT + " FROM p WHERE id = 99) EXCEPT SELECT 1", REFUSED},
            {"SELECT * FROM (SELECT " + PRODUCT + " FROM p WHERE id = 99) EXCEPT SELECT 1", REFUSED},
        });
    }

    @Test
    public void aFirstOperandCoercedToAnotherKindIsNotFolded() {
        table();
        assertCells(new String[][] {
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 EXCEPT SELECT 1.5::FLOAT", ""},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 EXCEPT SELECT 1.5::DECFLOAT", ""},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 INTERSECT SELECT 1 UNION ALL SELECT 2", "2.000000"},
            {"SELECT 1 UNION ALL SELECT " + PRODUCT + " FROM p WHERE id = 99 INTERSECT SELECT 2", "1.000000"},
            {"SELECT 1 FROM p WHERE id = 99 INTERSECT SELECT " + PRODUCT + " FROM p WHERE id = 99", ""},
            {"SELECT 1::NUMBER(38,6) INTERSECT SELECT " + PRODUCT + " FROM p WHERE id = 99", ""},
        });
    }

    @Test
    public void aLaterOperandOfASubtractionOrIntersectionIsNotFolded() {
        table();
        assertCells(new String[][] {
            {"SELECT 1 EXCEPT SELECT " + PRODUCT + " FROM p WHERE id = 99", "1.000000"},
            {"SELECT 1 INTERSECT SELECT " + PRODUCT + " FROM p WHERE id = 99", ""},
            {"SELECT 1 EXCEPT SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99", "1.000000"},
            {"SELECT 1 UNION ALL SELECT 2 EXCEPT SELECT " + PRODUCT + " FROM p WHERE id = 99",
                "1.000000 ;; 2.000000"},
            {"SELECT " + PRODUCT + " FROM p WHERE id = 99 UNION ALL SELECT 1 EXCEPT SELECT 2", "1.000000"},
            {"SELECT 1 EXCEPT SELECT 2 UNION ALL SELECT " + PRODUCT + " FROM p WHERE id = 99", "1.000000"},
        });
    }

    @Test
    public void aTreeFoldsThroughARelationlessSubquery() {
        assertCells(new String[][] {
            {"SELECT 1 + (SELECT " + PRODUCT + ") WHERE 1 = 0",
                "REFUSED Numeric value '10000000000000000000000000000000001' is not recognized"},
            {"SELECT (SELECT " + PRODUCT + ") WHERE 1 = 0", REFUSED},
            {"SELECT 1 WHERE 1 = 0 AND 2 = (SELECT " + PRODUCT + ")", ""},
            {"SELECT (SELECT " + PRODUCT + ") - (SELECT " + PRODUCT + ") WHERE 1 = 0", ""},
            {"SELECT 1 + (SELECT 2 * 3), 1.5 * (SELECT 2.25 * 2), (SELECT " + PRODUCT + ") - (SELECT " + PRODUCT
                + ")", "7|6.750|0.000000"},
            {"SELECT (SELECT " + PRODUCT + ") * 0, (SELECT " + PRODUCT + ") + -(SELECT " + PRODUCT + ")",
                "0.000000|0.000000"},
            {"SELECT 0 * (SELECT " + PRODUCT + ") WHERE 1 = 0", ""},
        });
    }

    @Test
    public void aConversionConsumesATreeItsTypeHolds() {
        table();
        assertCells(new String[][] {
            {"SELECT (" + PRODUCT + ")::NUMBER(38,0) FROM p WHERE id = 99", ""},
            {"SELECT (" + PRODUCT + ")::NUMBER(35,0) FROM p WHERE id = 99", ""},
            {"SELECT (" + PRODUCT + ")::FLOAT FROM p WHERE id = 99", ""},
            {"SELECT (" + PRODUCT + ")::VARCHAR FROM p WHERE id = 99", ""},
            {"SELECT (" + PRODUCT + ")::DECFLOAT FROM p WHERE id = 99", ""},
            {"SELECT TO_NUMBER(" + PRODUCT + ", 38, 0) FROM p WHERE id = 99", ""},
            {"SELECT ((" + PRODUCT + ") + 1)::NUMBER(38,0) FROM p WHERE id = 99", ""},
            {"SELECT (1e17::NUMBER(38,0) * 1e17::NUMBER(38,0))::NUMBER(20,0) FROM p WHERE id = 99", ""},
            {"SELECT (" + PRODUCT + ")::NUMBER(38,6) FROM p WHERE id = 99", REFUSED},
            {"SELECT (" + PRODUCT + ")::NUMBER(38,5) FROM p WHERE id = 99", REFUSED},
            {"SELECT (" + PRODUCT + ")::NUMBER(34,0) FROM p WHERE id = 99", REFUSED},
            {"SELECT (" + PRODUCT + ")::NUMBER(38,6) WHERE 1 = 0", REFUSED},
            {"SELECT SYSTEM$TYPEOF(" + PRODUCT + ")", "NUMBER(38,6)[SB16]"},
        });
    }
}
