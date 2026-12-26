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
 * ARRAYS_OVERLAP of an exact number and a DOUBLE: they are one member where they hash alike, or where a whole number
 * is what the double's seventeen significant digits read. Two exact numbers meet by value.
 */
public class ArraysOverlapLongNumbersTest extends MeasuredCellsTestSupport {

    @Test
    public void exactAndDoubleMembers() {
        assertCells(new String[][] {
            {"SELECT ARRAYS_OVERLAP([123456789012345.67], ['123456789012345.67'::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([123456789012345.67], [123456789012345.67e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567890], ['12345678901234567890'::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567890], [1.2345678901234567e19])", "false"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567000], [1.2345678901234567e19])", "true"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567168], [1.2345678901234567e19])", "false"},
            {"SELECT ARRAYS_OVERLAP([9007199254740993], [9.007199254740993e15])", "true"},
            {"SELECT ARRAYS_OVERLAP([9007199254740992], [9.007199254740993e15])", "false"},
            {"SELECT ARRAYS_OVERLAP([0.1], [1e-1])", "true"},
            {"SELECT ARRAYS_OVERLAP([0.10], [1e-1])", "true"},
            {"SELECT ARRAYS_OVERLAP([0.10000000000000001], [1e-1])", "false"},
            {"SELECT ARRAYS_OVERLAP([0.1000000000000000055511151231257827], [1e-1])", "false"},
            {"SELECT ARRAYS_OVERLAP([2.000], [2e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([1e-1], [0.1])", "true"},
            {"SELECT ARRAYS_OVERLAP([1.1], [1.1e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([123.456], [123.456e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([1234567890.123456], [1234567890.123456e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([12345678901.2345678], [12345678901.2345678e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([1e300], [1e300])", "true"},
            {"SELECT ARRAYS_OVERLAP([OBJECT_CONSTRUCT('a', 2)], [OBJECT_CONSTRUCT('a', 2e0)])", "true"},
            {"SELECT ARRAYS_OVERLAP([1e-5::DOUBLE], [0.00001])", "true"},
            {"SELECT ARRAYS_OVERLAP([123456789012345678], [1.2345678901234568e17])", "false"},
            {"SELECT ARRAYS_OVERLAP([123456789012345680], [1.2345678901234568e17])", "true"},
            {"SELECT ARRAYS_OVERLAP([-9007199254740993], [-9.007199254740992e15])", "false"},
            {"SELECT ARRAYS_OVERLAP([1.5::DECFLOAT], [1.5e0])", "false"},
            {"SELECT ARRAYS_OVERLAP([2::DECFLOAT], [2e0])", "false"},
            {"SELECT ARRAYS_OVERLAP(['2'], [2e0])", "false"},
            {"SELECT ARRAYS_OVERLAP([TRUE], [1])", "false"},
            {"SELECT ARRAYS_OVERLAP([1.25], [1.25e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([3.3], [1.1e0 * 3])", "true"},
            {"SELECT ARRAYS_OVERLAP([4503599627370497.5], [4503599627370497.5e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([45035996273704.97], [45035996273704.97e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([4503599627370.497], [4503599627370.497e0])", "true"},
            {"SELECT ARRAYS_OVERLAP([9999999999999999], [1e16])", "false"},
            {"SELECT ARRAYS_OVERLAP([10000000000000000], [1e16])", "true"},
            {"SELECT ARRAYS_OVERLAP([1e16::NUMBER(38,0)], [1e16])", "true"},
            {"SELECT ARRAYS_OVERLAP([99999999999999999999999999999999999999], [1e38])", "false"},
            {"SELECT ARRAYS_OVERLAP([1234567890123456768], [1234567890123456768::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([9007199254740993000], [9007199254740993000::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([123456789012345678900], [123456789012345678900::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([123456789012345678], [123456789012345678::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567800], [12345678901234567800::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([1.234567890123456789], [1.234567890123456789::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([0.123456789012345678], [0.123456789012345678::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([4.35], [4.35::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([300000000000000000000000], [300000000000000000000000::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([-0.1], [-0.1::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([1152921504606846976], [1152921504606846976::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([999999999999999999], [999999999999999999::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([1000000000000000000], [1000000000000000000::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([9223372036854775807], [9223372036854775807::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([9223372036854775808], [9223372036854775808::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([18014398509481984], [18014398509481984::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([180143985094819840], [180143985094819840::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([1801439850948198400000], [1801439850948198400000::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([123456789012.345678], [123456789012.345678::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567.8], [12345678901234567.8::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([1.5::NUMBER(38,10)], [1.5::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([123456789012345.67::NUMBER(38,20)], [123456789012345.67::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([2::NUMBER(38,18)], [2::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567000::NUMBER(38,0)], [12345678901234567000::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567000::NUMBER(38,0)::VARIANT], "
                + "[12345678901234567000::DOUBLE::VARIANT])", "true"},
            {"SELECT ARRAYS_OVERLAP(ARRAY_CONSTRUCT(123456789012345.67::NUMBER(20,2)), "
                + "ARRAY_CONSTRUCT(123456789012345.67::DOUBLE))", "false"},
            {"SELECT ARRAYS_OVERLAP(PARSE_JSON('[123456789012345.67]'), "
                + "ARRAY_CONSTRUCT(123456789012345.67::DOUBLE))", "false"},
            {"SELECT ARRAYS_OVERLAP(PARSE_JSON('[12345678901234567890]'), "
                + "ARRAY_CONSTRUCT(12345678901234567890::DOUBLE))", "false"},
            {"SELECT ARRAYS_OVERLAP([0.3::NUMBER(10,5)], [0.3::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([OBJECT_CONSTRUCT('a', "
                + "2, 'b', 1)], [OBJECT_CONSTRUCT('b', 1::DOUBLE, 'a', 2)])", "true"},
            {"SELECT ARRAYS_OVERLAP([1.0], [1])", "true"},
            {"SELECT ARRAYS_OVERLAP([NULL], [NULL])", "true"},
            {"SELECT ARRAYS_OVERLAP(['a'], ['a'])", "true"},
            {"SELECT ARRAYS_OVERLAP([9007199254740993], [9007199254740993::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([2], [2::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([1.5], [1.5::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([0.1], [0.1::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([[2]], [[2::DOUBLE]])", "true"},
            {"SELECT ARRAYS_OVERLAP([0], [-0::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([9007199254740992], [9007199254740993::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([0.3], [0.1::DOUBLE + 0.2::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([12345678901234570000], [1.2345678901234567e19::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567000], [1.2345678901234567e19::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([0.30000000000000004], [0.1::DOUBLE + 0.2::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([2::DOUBLE], [2])", "true"},
            {"SELECT ARRAYS_OVERLAP([9007199254740993::DOUBLE], [9007199254740992])", "true"},
            {"SELECT ARRAYS_OVERLAP([9007199254740993::DOUBLE], [9007199254740993])", "false"},
            {"SELECT ARRAYS_OVERLAP(['NaN'::DOUBLE], ['NaN'::DOUBLE])", "true"},
            {"SELECT ARRAYS_OVERLAP([1e300::DOUBLE], [1e300])", "true"},
            {"SELECT ARRAYS_OVERLAP([123456789012345.67], [123456789012345.67::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([9007199254740995.5], [9007199254740995.5::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([12345678901234567.5], [12345678901234567.5::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([1234567890123456790000], [1234567890123456790000::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([2234567890123456780000], [2234567890123456780000::DOUBLE])", "false"},
            {"SELECT ARRAYS_OVERLAP([OBJECT_CONSTRUCT('a', "
                + "0.3)], [OBJECT_CONSTRUCT('a', 0.1::DOUBLE + 0.2::DOUBLE)])", "false"},
        });
    }
}
