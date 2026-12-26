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
 * A VARIANT refused by its cast is echoed as a client reads it, a DOUBLE it holds in fifteen decimals.
 */
public class CastRefusalContainerTextTest extends MeasuredCellsTestSupport {

    @Test
    public void anObjectHoldingADouble() {
        assertAnswer("REFUSED Failed to cast variant value {\"a\":1.000000000000000e+00} to REAL",
            "SELECT PARSE_JSON('{\"a\":1e0}')::DOUBLE");
        assertAnswer("REFUSED Failed to cast variant value [1.000000000000000e+00,2] to DATE",
            "SELECT PARSE_JSON('[1e0, 2]')::DATE");
        assertAnswer("REFUSED Failed to cast variant value {\"a\":1} to BOOLEAN",
            "SELECT PARSE_JSON('{\"a\":1}')::BOOLEAN");
    }
}
