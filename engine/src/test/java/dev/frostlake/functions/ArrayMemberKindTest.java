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

/** An array's member is found by its value and its kind: a number is not the text that spells it. */
public class ArrayMemberKindTest extends MeasuredCellsTestSupport {

    @Test
    public void aNumberIsNotItsText() {
        engine.execute("CREATE TABLE n (v VARIANT)");
        engine.execute("INSERT INTO n SELECT 5");
        engine.execute("CREATE TABLE m (a ARRAY)");
        engine.execute("INSERT INTO m SELECT ['5']");
        engine.execute("INSERT INTO m SELECT [5, 6]");
        assertCells(new String[][] {
            {"SELECT ARRAYS_OVERLAP([2], [2::DOUBLE]) AS a, ARRAY_CONTAINS(5::VARIANT, ['5']) AS b",
                "true|false"},
            {"SELECT ARRAY_CONTAINS('5'::VARIANT, ['5']), ARRAY_CONTAINS('5'::VARIANT, [5]), "
                    + "ARRAY_CONTAINS(TRUE::VARIANT, ['true']), ARRAY_CONTAINS(5::VARIANT, [5::DOUBLE])",
                "true|false|false|true"},
            {"SELECT ARRAY_POSITION(5::VARIANT, ['5']) AS p, ARRAY_CONTAINS(2::VARIANT, [2::DOUBLE]) AS q, "
                    + "ARRAY_CONTAINS('a'::VARIANT, ['a']) AS r",
                "null|true|true"},
            {"SELECT ARRAY_POSITION(5::VARIANT, ['5', 5]), ARRAY_POSITION(5::VARIANT, ['5'])",
                "1|null",
                ENGINE_ONLY},
            {"SELECT ARRAY_SIZE(m.a) FROM n JOIN m ON ARRAY_CONTAINS(n.v, m.a)",
                "2"},
            {"SELECT ARRAY_SIZE(m.a) FROM n JOIN m ON ARRAY_CONTAINS(n.v, m.a) OR FALSE",
                "2"}
        });
    }
}
