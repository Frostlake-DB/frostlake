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
 * A FLOAT beside an exact number compares as a double wherever the two meet: an equality, a list, a subquery's members
 * and the keys of a correlated subquery answer alike, for numbers of more digits than a double tells apart too.
 */
public class FloatAmongExactMembersTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE nf (f FLOAT, n NUMBER(20))");
        engine.execute("INSERT INTO nf SELECT 1234567890123456789, 1234567890123456768");
    }

    @Test
    public void aSubquerysMembersCompareAsAnEqualityDoes() {
        assertAnswer("true", "SELECT 1234567890123456789::FLOAT IN (SELECT 1234567890123456768)");
        assertAnswer("true", "SELECT 1234567890123456789::FLOAT = 1234567890123456768");
        assertEngineAnswer("true|true|true|true|false|true", "SELECT f = n, f IN (n), f IN (SELECT n FROM nf),"
            + " n IN (SELECT f FROM nf), f NOT IN (SELECT n FROM nf), f = ANY (SELECT n FROM nf) FROM nf");
        assertEngineAnswer("true|false", "SELECT 1234567890123456789::FLOAT IN (SELECT 1234567890123456768),"
            + " 1234567890123456789 IN (SELECT 1234567890123456768)");
        assertEngineAnswer("1", "SELECT COUNT(*) FROM nf WHERE f IN (SELECT n FROM nf)");
    }

    @Test
    public void ordinaryNumbersZeroesAndNonFiniteOnesAreFoundToo() {
        assertEngineAnswer("true|true|true|false|false|true|true", "SELECT 1.5::FLOAT IN (SELECT 1.50),"
            + " 0.1 IN (SELECT 0.1::FLOAT), '-0.0'::FLOAT IN (SELECT 0), 1 IN (SELECT 'inf'::FLOAT),"
            + " 1::FLOAT IN (SELECT 2), 'nan'::FLOAT IN (SELECT 'nan'::FLOAT), 'inf'::FLOAT IN (SELECT 'inf'::FLOAT)");
        assertEngineAnswer("null", "SELECT 1::FLOAT IN (SELECT column1 FROM VALUES (2), (NULL))");
    }

    @Test
    public void theKeysOfACorrelatedSubqueryMeetAlike() {
        assertEngineAnswer("1", "SELECT COUNT(*) FROM nf a WHERE EXISTS (SELECT 1 FROM nf b WHERE b.n = a.f)");
        assertEngineAnswer("1", "SELECT COUNT(*) FROM nf a WHERE EXISTS (SELECT 1 FROM nf b WHERE b.f = a.n)");
        assertEngineAnswer("0", "SELECT COUNT(*) FROM nf a WHERE NOT EXISTS (SELECT 1 FROM nf b WHERE b.n = a.f)");
        assertEngineAnswer("1", "SELECT (SELECT COUNT(*) FROM nf b WHERE b.n = a.f) FROM nf a");
        engine.execute("INSERT INTO nf VALUES (2, 2), (2.5, 3)");
        assertEngineAnswer("2.0 ;; 2.5", "SELECT f FROM nf a WHERE f < 9 AND f IN (SELECT b.f FROM nf b WHERE b.n = a.n)"
            + " ORDER BY f");
        assertEngineAnswer("2", "SELECT COUNT(*) FROM nf a WHERE EXISTS (SELECT 1 FROM nf b WHERE b.n = a.f)");
    }
}
