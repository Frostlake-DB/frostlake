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
package dev.frostlake.udf;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A SQL function whose body is a scalar subquery reading its parameters answers for constant and non-constant
 * arguments alike, a NULL one included; typing such a call plans the body without the call's scope, which fails and
 * is answered another way, so it is no failure of the statement's (live-verified answers).
 */
public class SqlUdfSubqueryBodyArgumentsTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void function() {
        engine.execute("CREATE OR REPLACE FUNCTION close2(so OBJECT, eo OBJECT) RETURNS OBJECT LANGUAGE SQL IMMUTABLE"
            + " AS '(select case when eo is null then so else object_insert(so, ''r'', eo, true) end as o)'");
    }

    @Test
    public void everyArgumentFormAnswers() {
        assertCells(new String[][] {
            {"SELECT close2(NULL, NULL)", "null"},
            {"SELECT close2(OBJECT_CONSTRUCT('a', 1), NULL)::VARCHAR", "{\"a\":1}"},
            {"SELECT close2(OBJECT_CONSTRUCT('a', 1), OBJECT_CONSTRUCT('b', 2))::VARCHAR", "{\"a\":1,\"r\":{\"b\":2}}"},
            {"SELECT close2(OBJECT_CONSTRUCT('a', 1), NULL):a", "1"},
        });
    }
}
