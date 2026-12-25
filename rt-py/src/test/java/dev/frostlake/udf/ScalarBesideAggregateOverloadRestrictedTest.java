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

import org.junit.jupiter.api.Test;

/**
 * A scalar function and a user aggregate may share a name; a call runs the overload its arguments' types choose,
 * row by row for the scalar one and over the group for the aggregate, and neither may be called OVER a window. A
 * CREATE OR REPLACE AGGREGATE FUNCTION of a scalar one's signature replaces it (all live-verified). An argument
 * qualified by a lone relation's alias, in a correlated subquery as at the top level, chooses as a bare one does
 *.
 */
public class ScalarBesideAggregateOverloadRestrictedTest extends MeasuredCellsTestSupport {

    @Test
    public void anAliasQualifiedArgumentChoosesAsABareOneDoes() {
        engine.execute("CREATE OR REPLACE TABLE uq (v INT, s VARCHAR)");
        engine.execute("INSERT INTO uq VALUES (1, 'a'), (2, 'b')");
        assertAnswer("Function MIXQ successfully created.",
            "CREATE OR REPLACE FUNCTION mixq(x INT) RETURNS VARCHAR AS $$ 'scalar' || x $$");
        assertAnswer("Function MIXQ successfully created.",
            "CREATE OR REPLACE AGGREGATE FUNCTION mixq(x VARCHAR) RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = "
                + "'3.11' HANDLER = 'S' AS $$\nclass S:\n    def __init__(self):\n        self._s = ''\n    "
                + "@property\n    def aggregate_state(self):\n        return self._s\n    def accumulate(self, x):\n "
                + "       self._s += str(x)\n    def merge(self, other):\n        self._s += other\n    def "
                + "finish(self):\n        return 'agg:' + self._s\n$$");
        assertAnswer("1|scalar1 ;; 2|scalar2", "SELECT v, mixq(v) FROM uq ORDER BY 1");
        assertAnswer("1|scalar1 ;; 2|scalar2", "SELECT v, mixq(u2.v) FROM uq u2 ORDER BY 1");
        // Typed as the scalar, a correlated subquery over a FROM promises no one row and is refused.
        assertAnswer(unsupportedAt(8), "SELECT (SELECT mixq(u2.v) FROM uq u2 WHERE u2.v = uq.v) FROM uq ORDER BY 1");
        assertAnswer(unsupportedAt(8), "SELECT (SELECT mixq(v) FROM uq u2 WHERE u2.v = uq.v) FROM uq ORDER BY 1");
        assertAnswer("scalar1", "SELECT (SELECT mixq(u2.v) FROM uq u2 WHERE u2.v = 1)");
        assertAnswer(unsupportedAt(24),
            "SELECT v FROM uq WHERE (SELECT mixq(u2.v) FROM uq u2 WHERE u2.v = uq.v) = 'scalar1'");
        assertAnswer("1|scalar1 ;; 2|scalar2",
            "SELECT uq.v, l.m FROM uq, LATERAL (SELECT mixq(u2.v) m FROM uq u2 WHERE u2.v = uq.v) l ORDER BY 1");
        assertAnswer("agg:a ;; agg:b", "SELECT (SELECT mixq(u2.s) FROM uq u2 WHERE u2.v = uq.v) FROM uq ORDER BY 1");
    }
}
