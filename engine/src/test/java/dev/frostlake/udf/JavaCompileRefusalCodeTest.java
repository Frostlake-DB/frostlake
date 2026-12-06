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
 * An inline Java body that does not compile is refused at CREATE with {@code Error while compiling source:} and the
 * code and state the handler's run-time faults carry, 100315 and P0000, which a block's handler reads as SQLCODE and
 * SQLSTATE (live-verified).
 */
public class JavaCompileRefusalCodeTest extends MeasuredCellsTestSupport {

    @Test
    public void aBodyThatDoesNotCompileIsRefusedWithTheHandlersCode() {
        assertCells(new String[][] {
            {"EXECUTE IMMEDIATE $$ BEGIN CREATE OR REPLACE FUNCTION jbad(a INT) RETURNS INT LANGUAGE JAVA "
                + "HANDLER = 'H.run' AS 'class H { public static int run(int a) { return nope; } }'; RETURN 'none'; "
                + "EXCEPTION WHEN OTHER THEN RETURN SQLCODE || '|' || SQLSTATE || '|' "
                + "|| STARTSWITH(SQLERRM, 'Error while compiling source: ')::VARCHAR; END; $$",
                "100315|P0000|true"},
        });
    }
}
