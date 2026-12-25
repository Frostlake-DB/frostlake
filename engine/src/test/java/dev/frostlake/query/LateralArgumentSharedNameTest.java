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
 * An argument of a lateral table function reads the relations to its left: a bare name two of them carry is ambiguous
 * there, joined by a comma, by ON or by USING, where a USING join's own key is its merged value.
 */
public class LateralArgumentSharedNameTest extends MeasuredCellsTestSupport {

    private static final String AMBIGUOUS = "REFUSED SQL compilation error: | ambiguous column name 'A'";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE p (id INT, a ARRAY, b ARRAY)");
        engine.execute("CREATE TABLE q (id INT, a ARRAY, c ARRAY)");
        engine.execute("INSERT INTO p SELECT 1, ARRAY_CONSTRUCT(1, 2), ARRAY_CONSTRUCT(5)");
        engine.execute("INSERT INTO q SELECT 1, ARRAY_CONSTRUCT(3), ARRAY_CONSTRUCT(6)");
    }

    @Test
    public void aNameTwoRelationsCarryIsAmbiguous() {
        assertAnswer(AMBIGUOUS, "SELECT f.value FROM p, q, LATERAL FLATTEN(INPUT => a) f");
        assertEngineAnswer(AMBIGUOUS, "SELECT f.value FROM p JOIN q USING (id), LATERAL FLATTEN(INPUT => a) f");
        assertEngineAnswer(AMBIGUOUS, "SELECT f.value FROM p JOIN q USING (id), TABLE(FLATTEN(INPUT => a, OUTER => TRUE)) f");
        assertEngineAnswer(AMBIGUOUS, "SELECT f.value FROM p JOIN q USING (id) JOIN LATERAL FLATTEN(INPUT => a) f");
        assertEngineAnswer(AMBIGUOUS,
            "SELECT f.value FROM p JOIN q USING (id), LATERAL (SELECT value FROM TABLE(FLATTEN(INPUT => a))) f");
        assertEngineAnswer("REFUSED SQL compilation error: | ambiguous column name 'T'",
            "SELECT s.value FROM (SELECT 1 id, 'x,y' t) p JOIN (SELECT 1 id, 'z' t) q USING (id),"
                + " LATERAL SPLIT_TO_TABLE(t, ',') s");
    }

    @Test
    public void aNameOneRelationCarriesAndTheMergedKeyAreRead() {
        assertAnswer("5", "SELECT f.value FROM p JOIN q USING (id), LATERAL FLATTEN(INPUT => b) f");
        assertAnswer("1 ;; 2", "SELECT f.value FROM p JOIN q USING (id), LATERAL FLATTEN(INPUT => p.a) f ORDER BY 1");
        assertAnswer("1", "SELECT f.value FROM p JOIN q USING (id), LATERAL FLATTEN(INPUT => ARRAY_CONSTRUCT(id)) f");
    }
}
