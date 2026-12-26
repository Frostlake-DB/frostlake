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
 * HASH of an exact number beside HASH of its DOUBLE: a whole number hashes every digit, any other number the double
 * nearest to it, and a member of a container as the number alone.
 */
public class HashOfNumberAndDoubleTest extends MeasuredCellsTestSupport {

    @Test
    public void exactAndDouble() {
        assertCells(new String[][] {
            {"SELECT HASH(12345678901234567000) = HASH(12345678901234567000::DOUBLE)", "false"},
            {"SELECT HASH(123456789012345.67) = HASH(123456789012345.67::DOUBLE)", "false"},
            {"SELECT HASH(9007199254740993000) = HASH(9007199254740993000::DOUBLE)", "false"},
            {"SELECT HASH(9007199254740993) = HASH(9007199254740993::DOUBLE)", "false"},
            {"SELECT HASH(1.234567890123456789) = HASH(1.234567890123456789::DOUBLE)", "true"},
            {"SELECT HASH(9223372036854775808) = HASH(9223372036854775808::DOUBLE)", "true"},
            {"SELECT HASH(1.5) = HASH(1.5::DOUBLE)", "true"},
            {"SELECT HASH([2]) = HASH([2::DOUBLE])", "true"},
            {"SELECT HASH({'a': 1}) = HASH({'a': 1::FLOAT})", "true"},
            {"SELECT HASH(2) = HASH(3)", "false", ENGINE_ONLY},
            {"SELECT HASH([2]) = HASH([3])", "false", ENGINE_ONLY},
        });
    }

    @Test
    public void aLongFractionHashesItsDigits() {
        assertCells(new String[][] {
            {"SELECT HASH(12345678901234567.8) = HASH(12345678901234567.8::DOUBLE)", "false"},
            {"SELECT HASH(0.3) = HASH(0.3::DOUBLE)", "true"},
            {"SELECT HASH(999999999999999999) = HASH(999999999999999999::DOUBLE)", "false"},
        });
    }
}
