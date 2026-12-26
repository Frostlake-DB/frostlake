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
 * A bare name in a table function's argument that two relations to its left carry is ambiguous, whatever type the two
 * columns have and whether the relations hold rows; a qualified name, a name one relation carries and a lambda's own
 * parameter are not.
 */
public class AmbiguousTableFunctionArgumentTest extends MeasuredCellsTestSupport {

    private static final String AMBIGUOUS_ID = "REFUSED SQL compilation error: | ambiguous column name 'ID'";

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, a ARRAY)");
        engine.execute("CREATE OR REPLACE TABLE q (id INT, a ARRAY, v INT)");
    }

    private void seed() {
        engine.execute("INSERT INTO p SELECT 1, ARRAY_CONSTRUCT(1, 2)");
        engine.execute("INSERT INTO q SELECT 1, ARRAY_CONSTRUCT(3), 2");
    }

    @Test
    public void aNameTwoRelationsCarryIsAmbiguousBeforeItsTypeIsJudged() {
        assertAnswer(AMBIGUOUS_ID, "SELECT 1 FROM p, q, LATERAL FLATTEN(INPUT => id) x");
        assertEngineAnswer("REFUSED SQL compilation error: | ambiguous column name 'A'",
            "SELECT 1 FROM p, q, LATERAL FLATTEN(INPUT => a) x");
        seed();
        assertAnswer(AMBIGUOUS_ID, "SELECT 1 FROM p, q, LATERAL FLATTEN(INPUT => id) x");
        for (final String from : new String[] {"p, q, TABLE(FLATTEN(id)) x", "p, q, TABLE(FLATTEN(INPUT => id + 1)) x",
            "p JOIN q ON p.id = q.id, TABLE(FLATTEN(INPUT => id)) x", "p, q, LATERAL SPLIT_TO_TABLE(id, ',') x"}) {
            assertEngineAnswer(AMBIGUOUS_ID, "SELECT 1 FROM " + from);
        }
        assertEngineAnswer("REFUSED SQL compilation error: | ambiguous column name 'A'",
            "SELECT 1 FROM p, q, LATERAL FLATTEN(INPUT => a) x");
    }

    @Test
    public void aNameOneRelationAnswersIsReadAsBefore() {
        seed();
        final String notStructured =
            "REFUSED SQL compilation error: | invalid type [NUMBER(38,0)] for parameter 'INPUT'";
        assertEngineAnswer(notStructured, "SELECT 1 FROM p, q, TABLE(FLATTEN(INPUT => v)) x");
        assertEngineAnswer(notStructured, "SELECT 1 FROM p JOIN q USING (id), TABLE(FLATTEN(INPUT => id)) x");
        assertEngineAnswer("1 ;; 2", "SELECT x.value FROM p, q, LATERAL FLATTEN(INPUT => p.a) x ORDER BY x.index");
        assertEngineAnswer("2 ;; 3",
            "SELECT x.value::INT FROM p, q, LATERAL FLATTEN(INPUT => TRANSFORM(p.a, id -> id + 1)) x ORDER BY 1");
    }
}
