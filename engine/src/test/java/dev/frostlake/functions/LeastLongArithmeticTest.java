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

/** Exact arithmetic at the two ends of the 64-bit range goes on into the wider numbers and never wraps. */
public class LeastLongArithmeticTest extends MeasuredCellsTestSupport {

    @Test
    public void theLeastWholeNumberNegates() {
        engine.execute("CREATE TABLE l (x INT)");
        engine.execute("INSERT INTO l VALUES (-9223372036854775807)");
        assertCells(new String[][] {
            {"SELECT -(x - 1) AS y FROM (SELECT -9223372036854775807 AS x)",
                "9223372036854775808"},
            {"SELECT -(x - 1), -(-(x - 1)), ABS(x - 1), SIGN(x - 1), -x FROM l",
                "9223372036854775808|-9223372036854775808|9223372036854775808|-1|9223372036854775807"},
            {"SELECT (x - 1) - 1, (x - 1) * -1, (x - 1) / -1, (x - 1) % -1, MOD(x - 1, -1), -(x - 1) + 1, 1 "
                    + "- (x - 1) FROM l",
                "-9223372036854775809|9223372036854775808|9223372036854775808.000000|0|0|9223372036854775809|922"
                    + "3372036854775809"},
            {"SELECT SUM(x), SUM(-x), AVG(x), MAX(-x) FROM (SELECT x - 1 AS x FROM l UNION ALL SELECT x - 1 "
                    + "FROM l)",
                "-18446744073709551616|18446744073709551616|-9223372036854775808.000000|9223372036854775808"},
            {"SELECT SUM(-x) OVER () FROM (SELECT x - 1 AS x FROM l UNION ALL SELECT x - 1 FROM l)",
                "18446744073709551616 ;; 18446744073709551616"}
        });
    }

    @Test
    public void aBlockNegatesItToo() {
        assertAnswer("9223372036854775808", "EXECUTE IMMEDIATE $$ DECLARE x NUMBER(38,0) DEFAULT -9223372036854775807; "
            + "BEGIN x := -(x - 1); RETURN x::VARCHAR; END $$");
    }
}
