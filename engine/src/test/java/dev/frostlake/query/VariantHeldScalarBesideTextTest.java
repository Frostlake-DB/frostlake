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
 * A BOOLEAN or a number a VARIANT holds, handed out bare by FLATTEN or a path, compared with a text: it is the VARIANT
 * it is on either side of the comparison, so a text spelling neither is another value and no failed conversion.
 */
public class VariantHeldScalarBesideTextTest extends MeasuredCellsTestSupport {

    private static final String MEMBERS = " FROM vt, LATERAL FLATTEN(input => vt.v:a) f ORDER BY vt.id, f.index";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE vt (id INT, v VARIANT, s VARCHAR)");
        engine.execute("INSERT INTO vt SELECT 1, PARSE_JSON('{\"a\":[true,\"x1\",3,false]}'), 'x1'");
        engine.execute("INSERT INTO vt SELECT 2, PARSE_JSON('{\"a\":[true,\"x1\",3,false]}'), 'true'");
    }

    @Test
    public void bothOrdersOfAnEqualityAnswerAlike() {
        final String flattened = " FROM TABLE(FLATTEN(PARSE_JSON('[true, \"x1\"]')))";
        assertAnswer("false ;; true", "SELECT value = 'x1'::VARCHAR" + flattened);
        assertAnswer("false ;; true", "SELECT 'x1'::VARCHAR = value" + flattened);
        assertEngineAnswer("false|false|true ;; true|true|false ;; false|false|true ;; false|false|true ;; "
                + "true|true|false ;; false|false|true ;; false|false|true ;; false|false|true",
            "SELECT f.value = vt.s, vt.s = f.value, f.value <> vt.s" + MEMBERS);
        assertEngineAnswer("2", "SELECT COUNT(*) FROM vt, LATERAL FLATTEN(input => vt.v:a) f WHERE f.value = vt.s");
        // The word is compared as the VARIANT spells it.
        assertEngineAnswer("true|false", "SELECT v:a[0] = 'true', v:a[0] = 'TRUE' FROM vt WHERE id = 1");
    }

    @Test
    public void aMembershipComparesAsTheEqualityDoes() {
        final String members = "false ;; true ;; false ;; false ;; true ;; false ;; false ;; false";
        assertEngineAnswer(members, "SELECT f.value IN (vt.s, 'zz')" + MEMBERS);
        final String either = "true ;; true ;; false ;; false ;; true ;; true ;; false ;; false";
        assertEngineAnswer(either, "SELECT f.value IN (SELECT s FROM vt)" + MEMBERS);
        assertEngineAnswer(either, "SELECT f.value = ANY (SELECT s FROM vt)" + MEMBERS);
        assertEngineAnswer(members, "SELECT f.value IN (SELECT u.s FROM vt u WHERE u.id = vt.id)" + MEMBERS);
        assertEngineAnswer("false ;; false", "SELECT s IN (SELECT v:a[2] FROM vt) FROM vt ORDER BY id");
        assertEngineAnswer("true", "SELECT 3 IN (SELECT v:a[2] FROM vt)");
        assertEngineAnswer("false ;; false", "SELECT s = ANY (SELECT v:a[2] FROM vt) FROM vt ORDER BY id");
        assertEngineAnswer("false|true ;; false|false", "SELECT s IN (SELECT u.v:a[2] FROM vt u WHERE u.id = vt.id),"
            + " s IN (SELECT u.v:a[1] FROM vt u WHERE u.id = vt.id) FROM vt ORDER BY id");
    }

    @Test
    public void aNullSafeComparisonAnswersToo() {
        assertEngineAnswer("false|true ;; true|false ;; false|true ;; false|true ;; true|false ;; false|true ;; "
                + "false|true ;; false|true",
            "SELECT EQUAL_NULL(f.value, vt.s), f.value IS DISTINCT FROM vt.s" + MEMBERS);
    }

    @Test
    public void aBooleanColumnStillReadsTheTextAsABoolean() {
        assertAnswer("REFUSED Boolean value 'x1' is not recognized", "SELECT (id = 1) = s FROM vt WHERE id = 1");
        assertAnswer("REFUSED Boolean value 'abc' is not recognized", "SELECT (1 = 1) IN ('abc')");
    }
}
