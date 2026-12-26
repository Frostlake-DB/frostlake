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

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * EXISTS stands where a whole condition stands: in parentheses, beside AND and OR, in a list, as an argument, in a
 * CASE's WHEN. As an operand of a comparison, of IS DISTINCT FROM, of LIKE, as a bound of BETWEEN and under a sign it
 * is a syntax error at the EXISTS, and a second one at its query's SELECT.
 */
public class ExistsOperandPlaceTest extends MeasuredCellsTestSupport {

    @Test
    public void anExistsIsNoOperandOfAComparison() {
        assertCells(new String[][] {
            {"SELECT (1 IN (SELECT 1)) = EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 27 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 35 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE = EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 14 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 22 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE <> EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 15 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 23 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT 1 WHERE TRUE = EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 30 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE < EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 14 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 22 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE IS NOT DISTINCT FROM EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 41 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE LIKE EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 17 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 25 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE BETWEEN EXISTS (SELECT 1) AND TRUE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 20 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 28 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE BETWEEN TRUE AND EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 37 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT -EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 8 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 16 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE RLIKE EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 18 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 26 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE = EXISTS (SELECT 1)::VARCHAR",
                "REFUSED SQL compilation error: | syntax error line 1 at position 14 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 22 unexpected 'SELECT'.", ENGINE_ONLY},
            {"SELECT TRUE = EXISTS (SELECT 1) AND TRUE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 14 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 22 unexpected 'SELECT'.", ENGINE_ONLY},
        });
    }

    @Test
    public void anExistsThatIsAWholeConditionIsAnswered() {
        assertCells(new String[][] {
            {"SELECT TRUE = (EXISTS (SELECT 1))",
                "true"},
            {"SELECT TRUE AND EXISTS (SELECT 1)",
                "true"},
            {"SELECT TRUE IN (EXISTS (SELECT 1))",
                "true"},
            {"SELECT IFF(EXISTS (SELECT 1), 1, 2)",
                "1"},
            {"SELECT CASE WHEN EXISTS (SELECT 1) THEN 1 END",
                "1"},
            {"SELECT TRUE = NOT EXISTS (SELECT 1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 14 unexpected 'NOT'."},
            {"SELECT EXISTS (SELECT 1) = TRUE",
                "REFUSED SQL compilation error: | syntax error line 1 at position 25 unexpected '='."},
        });
    }

    @Test
    public void theRefusalIsTwoLines() {
        assertCells(new String[][] {
            {"SELECT 1 = EXISTS (SELECT 1) AS x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 11 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 19 unexpected 'SELECT'."},
            {"SELECT 1 BETWEEN 0 AND EXISTS (SELECT 1) AS x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 23 unexpected "
                + "'EXISTS'. | syntax error line 1 at position 31 unexpected 'SELECT'."},
        });
    }
}
