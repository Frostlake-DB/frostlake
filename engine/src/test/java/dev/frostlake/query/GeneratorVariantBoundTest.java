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
 * A GENERATOR bound that is a VARIANT is no constant, written with its name or without, and is echoed as the plan
 * folds it.
 */
public class GeneratorVariantBoundTest extends MeasuredCellsTestSupport {

    @Test
    public void bounds() {
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(3::VARIANT))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be constant, "
                    + "found 'CAST(3 AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(3::VARIANT, 1))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be constant, "
                    + "found 'CAST(3 AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => NVL(3::VARIANT, 1)))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be constant, "
                    + "found 'CAST(3 AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => IFF(TRUE, 3::VARIANT, NULL)))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be constant, "
                    + "found 'ENSURE_NULLABLE(CAST(3 AS VARIANT))'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => PARSE_JSON(NULL)))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be constant, "
                    + "found 'PARSE_JSON(null)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => {*}))",
                "REFUSED SQL compilation error: | Use of * as a function argument is only allowed in the "
                    + "SELECT clause."},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 3))", "3"},
        });
    }
}
