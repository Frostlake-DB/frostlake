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
 * A window call in a grouped query's ORDER BY, as the not-a-valid-order-by-expression refusal echoes it: re-printed
 * from its plan, a cast written with {@code ::} as the conversion the plan runs and a predicate key cast to the
 * BOOLEAN it yields (live-verified).
 */
public class WindowOrderKeyPlanEchoTest extends MeasuredCellsTestSupport {

    private void table() {
        engine.execute("CREATE OR REPLACE TABLE fy (id INT, b INT, s VARCHAR, f FLOAT)");
        engine.execute("INSERT INTO fy VALUES (1, 1, '3', 1.5), (2, 2, '4', 2.5)");
    }

    @Test
    public void aWrittenCastIsThePlansConversion() {
        table();
        assertAnswer("REFUSED SQL compilation error: | [SUM(SUM(TO_NUMBER(FY.S))) OVER ()] is not a valid order by "
                + "expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(SUM(s::INT)) OVER ()");
        assertAnswer("REFUSED SQL compilation error: | [SUM(SUM(TO_NUMBER(FY.S))) OVER ()] is not a valid order by "
                + "expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(SUM(CAST(s AS INT))) OVER ()");
        assertAnswer("REFUSED SQL compilation error: | [SUM(SUM(CAST(FY.S AS FLOAT))) OVER ()] is not a valid order "
                + "by expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(SUM(s::FLOAT)) OVER ()");
        assertAnswer("REFUSED SQL compilation error: | [SUM(SUM(CAST(FY.F AS NUMBER(38,0)))) OVER (PARTITION BY "
                + "CAST(FY.B AS VARCHAR(134217728)))] is not a valid order by expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(SUM(f::INT)) OVER (PARTITION BY b::VARCHAR)");
        assertAnswer("REFUSED SQL compilation error: | [SUM(SUM(FY.ID)) OVER ()] is not a valid order by expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(SUM(id::INT)) OVER ()");
    }

    @Test
    public void theKeysArePrintedAsThePlanHoldsThem() {
        table();
        assertAnswer("REFUSED SQL compilation error: | [SUM(MAX(TO_NUMBER(FY.S, 10, 2))) OVER (PARTITION BY "
                + "TO_NUMBER(FY.S))] is not a valid order by expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(MAX(s::NUMBER(10,2))) OVER (PARTITION BY s::INT)");
        assertAnswer("REFUSED SQL compilation error: | [SUM(SUM(FY.ID)) OVER (PARTITION BY CAST(FY.B > 1 AS BOOLEAN) "
                + "ORDER BY TO_NUMBER(MAX(FY.S)) DESC NULLS FIRST)] is not a valid order by expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(SUM(id)) OVER (PARTITION BY b > 1 ORDER BY MAX(s)::INT "
                + "DESC)");
        assertAnswer("REFUSED SQL compilation error: | [SUM(SUM(FY.ID)) OVER (ORDER BY CAST((MAX(FY.ID)) > 1 AS "
                + "BOOLEAN) ASC NULLS LAST)] is not a valid order by expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(SUM(id)) OVER (ORDER BY MAX(id) > 1)");
        assertAnswer("REFUSED SQL compilation error: | [SUM(SUM(CAST(FY.ID AS FLOAT))) OVER (ORDER BY CAST(MAX(FY.ID) "
                + "AS VARCHAR(134217728)) ASC NULLS LAST)] is not a valid order by expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY SUM(SUM(id::FLOAT)) OVER (ORDER BY MAX(id)::VARCHAR)");
        assertAnswer("REFUSED SQL compilation error: | [ROW_NUMBER() OVER (ORDER BY CAST(FY.B AS VARCHAR(134217728)) "
                + "ASC NULLS LAST)] is not a valid order by expression",
            "SELECT MAX(id) FROM fy GROUP BY b ORDER BY ROW_NUMBER() OVER (ORDER BY b::VARCHAR)");
        assertAnswer("REFUSED SQL compilation error: | [SUM(CAST(M AS FLOAT)) OVER ()] is not a valid order by "
                + "expression",
            "SELECT MAX(id) AS m FROM fy GROUP BY b ORDER BY SUM(m::FLOAT) OVER ()");
    }
}
