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

package dev.frostlake.dml;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * What an UPDATE's and a DELETE's EXPLAIN refuse of a correlated subquery the write would be refused for, each placed
 * at the subquery's query, and one a constant comparison keeps from being reached planned all the same.
 */
public class CorrelatedWritePlansTest extends MeasuredCellsTestSupport {

    @Test
    public void plansOfWrites() {
        engine.execute("CREATE TABLE lk (k INT, label VARCHAR)");
        engine.execute("INSERT INTO lk VALUES (1, 'one'), (2, 'two'), (3, 'three')");
        engine.execute("CREATE TABLE tg (id INT, s VARCHAR)");
        engine.execute("INSERT INTO tg VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        engine.execute("CREATE TABLE s2 (sid INT)");
        engine.execute("INSERT INTO s2 VALUES (1), (3)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 27",
            "EXPLAIN UPDATE tg SET s = (SELECT label FROM lk WHERE lk.k = tg.id)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 46",
            "EXPLAIN DELETE FROM tg USING s2 WHERE tg.s = (SELECT label FROM lk WHERE lk.k = s2.sid)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 35",
            "EXPLAIN UPDATE tg FROM s2 SET s = (SELECT label FROM lk WHERE lk.k = s2.sid) WHERE tg.id = s2.sid");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 27",
            "UPDATE tg FROM s2 SET s = (SELECT label FROM lk WHERE lk.k = s2.sid) WHERE tg.id = s2.sid AND tg.s = "
            + "(SELECT label FROM lk WHERE lk.k = 99)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 19",
            "UPDATE tg SET s = (SELECT label FROM lk WHERE lk.k = tg.id)");
    }

    @Test
    public void insideABlock() {
        engine.execute("CREATE TABLE lk (k INT, label VARCHAR)");
        engine.execute("INSERT INTO lk VALUES (1, 'one'), (2, 'two')");
        engine.execute("CREATE TABLE tg (id INT, s VARCHAR)");
        engine.execute("INSERT INTO tg VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        assertAnswer("REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 6 : SQL compilation error: | "
            + "Unsupported subquery type cannot be evaluated at line 1, position 19",
            "EXECUTE IMMEDIATE $$BEGIN UPDATE tg SET s = (SELECT label FROM lk WHERE lk.k = tg.id); END$$");
        assertAnswer("REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 6 : SQL compilation error: | "
            + "Unsupported subquery type cannot be evaluated at line 1, position 8",
            "EXECUTE IMMEDIATE $$BEGIN SELECT (SELECT label FROM lk WHERE lk.k = tg.id) FROM tg; END$$");
        assertEngineAnswer("REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 2 at position 2 : SQL compilation error: | "
            + "Unsupported subquery type cannot be evaluated at line 1, position 33",
            "EXECUTE IMMEDIATE $$BEGIN\n  UPDATE tg SET s = 'q' WHERE s = (SELECT label FROM lk WHERE lk.k = "
            + "tg.id);\nEND$$");
        assertEngineAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 8",
            "/* c */ SELECT (SELECT label FROM lk WHERE lk.k = tg.id) FROM tg");
    }
}
