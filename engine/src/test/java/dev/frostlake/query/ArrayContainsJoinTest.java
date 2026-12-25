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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.executor.operators.JoinOperator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A join whose condition ARRAY_CONTAINS opens, the value read from one side and the array from the other, compares
 * the pairs whose sides hold a member in common and not every pair, and answers what comparing every pair answers.
 */
public class ArrayContainsJoinTest extends BaseDatabaseTest {

    private static final int VALUES = 300;
    private static final int ARRAYS = 100;

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE a AS SELECT SEQ4() AS id, 'c' || SEQ4() AS x, SEQ4() AS n"
            + " FROM TABLE(GENERATOR(ROWCOUNT => " + VALUES + "))");
        engine.execute("CREATE TABLE b AS SELECT SEQ4() AS id, ARRAY_CONSTRUCT('c' || SEQ4(), 'c' || (SEQ4() + 100),"
            + " SEQ4()::FLOAT) AS arr FROM TABLE(GENERATOR(ROWCOUNT => " + ARRAYS + "))");
    }

    private void assertCompared(final String expected, final long pairs, final String sql) {
        final long before = JoinOperator.pairsCompared();
        assertEquals(expected, String.valueOf(engine.executeQuery(sql).getRows().get(0).getValues()), sql);
        if (!isLiveSnowflake()) {
            assertEquals(pairs, JoinOperator.pairsCompared() - before, "pairs compared by " + sql);
        }
    }

    @Test
    public void onlyPairsWithACommonMemberAreCompared() {
        assertCompared("[200, 19900, 9900]", 200,
            "SELECT COUNT(*), SUM(a.id), SUM(b.id) FROM a JOIN b ON ARRAY_CONTAINS(a.x::VARIANT, b.arr)");
        assertCompared("[200, 19900, 9900]", 200,
            "SELECT COUNT(*), SUM(a.id), SUM(b.id) FROM b JOIN a ON ARRAY_CONTAINS(a.x::VARIANT, b.arr)");
        assertCompared("[300, 200]", 200,
            "SELECT COUNT(*), COUNT(b.id) FROM a LEFT JOIN b ON ARRAY_CONTAINS(a.x::VARIANT, b.arr)");
        assertCompared("[300, 300]", 200,
            "SELECT COUNT(*), COUNT(a.id) FROM b FULL JOIN a ON ARRAY_CONTAINS(a.x::VARIANT, b.arr)");
        // A number is found by its value, whatever holds it.
        assertCompared("[100, 4950]", 100,
            "SELECT COUNT(*), SUM(a.id) FROM a JOIN b ON ARRAY_CONTAINS(TO_NUMBER(SUBSTR(a.x, 2))::VARIANT, b.arr)");
    }

    @Test
    public void aConjunctBehindIsJudgedForThosePairs() {
        assertCompared("[100]", 200,
            "SELECT COUNT(*) FROM a JOIN b ON ARRAY_CONTAINS(a.x::VARIANT, b.arr) AND a.id >= 100");
        // A conjunct ahead of the call, or beside it in an OR, leaves every pair to the condition.
        assertCompared("[100]", (long) VALUES * ARRAYS,
            "SELECT COUNT(*) FROM a JOIN b ON a.id >= 100 AND ARRAY_CONTAINS(a.x::VARIANT, b.arr)");
        assertCompared("[300]", (long) VALUES * ARRAYS,
            "SELECT COUNT(*) FROM a JOIN b ON ARRAY_CONTAINS(a.x::VARIANT, b.arr) OR a.id = 299");
    }

    @Test
    public void aMissingValueAndAMissingArrayJoinNothing() {
        engine.execute("INSERT INTO a SELECT 1000, NULL, NULL");
        engine.execute("INSERT INTO b SELECT 1000, NULL UNION ALL SELECT 1001, ARRAY_CONSTRUCT()");
        assertCompared("[200, 19900]", 200,
            "SELECT COUNT(*), SUM(a.id) FROM a JOIN b ON ARRAY_CONTAINS(a.x::VARIANT, b.arr)");
        assertCompared("[301, 200]", 200,
            "SELECT COUNT(*), COUNT(b.id) FROM a LEFT JOIN b ON ARRAY_CONTAINS(a.x::VARIANT, b.arr)");
    }
}
