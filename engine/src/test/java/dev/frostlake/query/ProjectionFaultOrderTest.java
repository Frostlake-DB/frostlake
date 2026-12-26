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
 * Which row's value a refused select list names: the operands of an operation are computed one after the other over a
 * batch of rows, and a list ordered by a plain select item is computed in that order.
 */
public class ProjectionFaultOrderTest extends MeasuredCellsTestSupport {

    @Test
    public void anOperandIsComputedOverTheBatchBeforeTheNext() {
        assertAnswer("REFUSED Number out of representable range: type FIXED[SB8](10,4){not null}, value 1234567.1234",
            "SELECT column1::NUMBER(10,4) + column2::NUMBER(10,4) FROM VALUES (1, 7654321.4321), (1234567.1234, "
                + "1)");
        assertEngineAnswer("REFUSED Number out of representable range: type FIXED[SB8](10,4){not null}, value 1234567.1234",
            "SELECT column2, 5 - (column1::NUMBER(10,4) * 2 + column2::NUMBER(10,4)) FROM VALUES (1, "
                + "7654321.4321), (1234567.1234, 1)");
        assertEngineAnswer("REFUSED Division by zero",
            "SELECT 1 / column1 + column2::NUMBER(10,4) FROM VALUES (1, 7654321.4321), (0, 1)");
    }

    @Test
    public void aListOrderedByAPlainItemIsComputedInThatOrder() {
        assertAnswer("REFUSED Number out of representable range: type FIXED[SB8](10,4){not null}, value 1234567.1234",
            "SELECT column1::NUMBER(10,4) c, column2 FROM VALUES (7654321.4321, 2), (1234567.1234, 1) ORDER BY "
                + "column2");
        assertEngineAnswer("REFUSED Number out of representable range: type FIXED[SB8](10,4){not null}, value 1234567.1234",
            "SELECT column1::NUMBER(10,4) c, column2 k FROM VALUES (7654321.4321, 1), (1234567.1234, 2) ORDER BY "
                + "k DESC");
        assertEngineAnswer("REFUSED Number out of representable range: type FIXED[SB8](10,4){not null}, value 7654321.4321",
            "SELECT column1::NUMBER(10,4) c, column2 FROM VALUES (7654321.4321, 2), (1234567.1234, 1) ORDER BY "
                + "column2 LIMIT 1");
    }
}
