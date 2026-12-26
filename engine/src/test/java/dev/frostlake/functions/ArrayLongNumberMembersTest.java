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
 * The members of an array beside a DOUBLE they round to, as each array function and HASH
 * meet them.
 */
public class ArrayLongNumberMembersTest extends MeasuredCellsTestSupport {

    @Test
    public void searches() {
        assertCells(new String[][] {
            {"SELECT ARRAY_CONTAINS(12345678901234567890::VARIANT, [1.2345678901234567e19]), "
                + "ARRAY_CONTAINS(9007199254740993::VARIANT, [9007199254740993::DOUBLE]), "
                + "ARRAY_CONTAINS(9007199254740992::VARIANT, [9007199254740993::DOUBLE])",
                "false|true|true"},
            {"SELECT ARRAY_POSITION(12345678901234567890::VARIANT, [1.2345678901234567e19])",
                "null"},
        });
    }

    @Test
    public void setOperations() {
        assertCells(new String[][] {
            {"SELECT ARRAY_INTERSECTION([12345678901234567890], "
                + "[1.2345678901234567e19])::VARCHAR, ARRAY_EXCEPT([9007199254740993], "
                + "[9007199254740993::DOUBLE])::VARCHAR",
                "[]|[]"},
            {"SELECT ARRAY_DISTINCT([12345678901234567890, 1.2345678901234567e19])::VARCHAR, "
                + "ARRAY_DISTINCT([9007199254740993, 9007199254740993::DOUBLE])::VARCHAR",
                "[12345678901234567890,12345678901234567000]|[9007199254740993]"},
        });
    }

    @Test
    public void hashes() {
        assertCells(new String[][] {
            {"SELECT HASH(9007199254740993.5) = HASH(9007199254740993.5::DOUBLE), "
                + "HASH(1234567890123456780000) = HASH(1234567890123456780000::DOUBLE), "
                + "HASH(9007199254740995.5) = HASH(9007199254740995.5::DOUBLE)",
                "false|false|false"},
        });
    }
}
