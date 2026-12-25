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
 * How a MERGE evaluates each target/source pair, measured on a live account: a bare name in the ON condition or a WHEN
 * condition reads the relation that has the column (the source alone in a WHEN NOT MATCHED condition), a correlated
 * scalar subquery the account cannot evaluate is refused as the statement compiles, a fault an ON or WHEN condition
 * raises fails the statement, and a target row that one source row updates while another updates or deletes it is
 * refused as nondeterministic unless ERROR_ON_NONDETERMINISTIC_MERGE is FALSE.
 */
public class MergePairEvaluationRestrictedTest extends MeasuredCellsTestSupport {

    @Test
    public void correlatedScalarSubqueries() {
        engine.execute("CREATE OR REPLACE TABLE tg2(id INT, s STRING)");
        engine.execute("INSERT INTO tg2 VALUES (1,'a'),(2,'b')");
        engine.execute("CREATE OR REPLACE TABLE lk(k INT, label STRING)");
        engine.execute("INSERT INTO lk VALUES (1,'one'),(3,'three'),(2,'two')");
        engine.execute("CREATE OR REPLACE TABLE s2(sid INT, w STRING)");
        engine.execute("INSERT INTO s2 VALUES (1,'p'),(3,'q')");
        engine.execute("CREATE OR REPLACE TABLE e2(sid INT, w STRING)");
        engine.execute("CREATE OR REPLACE TABLE tg3(id INT, n INT)");
        engine.execute("INSERT INTO tg3 VALUES (1,0),(2,0)");
        assertCells(new String[][] {
            {"MERGE INTO tg2 USING (SELECT 1 sid UNION ALL SELECT 3) src ON tg2.id = src.sid WHEN MATCHED "
                + "THEN UPDATE SET s = (SELECT label FROM lk WHERE lk.k = src.sid) WHEN NOT MATCHED THEN INSERT"
                + " VALUES (src.sid, (SELECT label FROM lk WHERE lk.k = src.sid))",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 203"},
            {"MERGE INTO tg2 USING (SELECT 1 sid UNION ALL SELECT 3) src ON tg2.id = src.sid WHEN MATCHED "
                + "THEN UPDATE SET s = (SELECT label FROM lk WHERE lk.k = src.sid LIMIT 1)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 113"},
            {"MERGE INTO tg3 USING (SELECT 1 sid UNION ALL SELECT 3) src ON tg3.id = src.sid WHEN MATCHED "
                + "THEN UPDATE SET n = (SELECT k FROM lk WHERE lk.k = src.sid)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 113"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED THEN UPDATE SET s = (SELECT label "
                + "FROM lk WHERE lk.k = tg2.id)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 77"},
            {"MERGE INTO tg2 t USING s2 s ON t.id = s.sid WHEN MATCHED THEN UPDATE SET s = (SELECT label "
                + "FROM lk WHERE lk.k = s.sid AND lk.k = t.id)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 78"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED AND (SELECT label FROM lk WHERE lk.k"
                + " = s2.sid) = 'one' THEN DELETE",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 61"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = (SELECT k FROM lk WHERE lk.k = s2.sid) WHEN MATCHED THEN"
                + " DELETE",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 37"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN NOT MATCHED AND (SELECT label FROM lk WHERE "
                + "lk.k = s2.sid) = 'three' THEN INSERT VALUES (9, 'z')",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 65"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED THEN UPDATE SET s = (SELECT w FROM "
                + "lk WHERE lk.k = 1)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 77"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = (SELECT k FROM lk WHERE lk.k = s2.sid) WHEN MATCHED AND "
                + "(SELECT label FROM lk WHERE lk.k = s2.sid) = 'x' THEN UPDATE SET s = (SELECT label FROM lk "
                + "WHERE lk.k = s2.sid) WHEN NOT MATCHED AND (SELECT label FROM lk WHERE lk.k = s2.sid) = 'x' "
                + "THEN INSERT VALUES (1, (SELECT label FROM lk WHERE lk.k = s2.sid))",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 37"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED AND (SELECT label FROM lk WHERE lk.k"
                + " = s2.sid) = 'x' THEN UPDATE SET s = (SELECT label FROM lk WHERE lk.k = s2.sid)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 130"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED AND (SELECT label FROM lk WHERE lk.k"
                + " = s2.sid) = 'x' THEN DELETE WHEN NOT MATCHED AND (SELECT label FROM lk WHERE lk.k = s2.sid)"
                + " = 'x' THEN INSERT VALUES (1, 'a')",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 61"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN NOT MATCHED AND (SELECT label FROM lk WHERE "
                + "lk.k = s2.sid) = 'x' THEN INSERT VALUES (1, (SELECT label FROM lk WHERE lk.k = s2.sid))",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 137"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN NOT MATCHED THEN INSERT VALUES (1, (SELECT "
                + "label FROM lk WHERE lk.k = s2.sid)) WHEN MATCHED THEN UPDATE SET s = (SELECT label FROM lk "
                + "WHERE lk.k = s2.sid)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 84"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid + 100 WHEN MATCHED THEN UPDATE SET s = (SELECT "
                + "label FROM lk WHERE lk.k = s2.sid)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 83"},
            {"MERGE INTO tg2 USING e2 ON tg2.id = e2.sid WHEN MATCHED THEN UPDATE SET s = (SELECT label "
                + "FROM lk WHERE lk.k = tg2.id)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 77"},
            {"SELECT (SELECT label FROM lk WHERE lk.k = s2.sid) FROM s2",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 8"},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED THEN UPDATE SET s = (SELECT label "
                + "FROM lk WHERE lk.k > 1)",
                "REFUSED Single-row subquery returns more than one row."},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN NOT MATCHED THEN INSERT (id, s) VALUES (sid,"
                + " (SELECT k FROM lk))",
                "REFUSED Single-row subquery returns more than one row."},
            {"MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN NOT MATCHED THEN INSERT (id, s) VALUES (sid,"
                + " (SELECT 1 / 0))",
                "REFUSED DML operation to table TG2 failed on column S with error: Division by zero"},
            {"EXECUTE IMMEDIATE $$ BEGIN CREATE OR REPLACE TABLE tg2(id INT, s STRING); INSERT INTO tg2 "
                + "VALUES (1,'a'),(2,'b'); MERGE INTO tg2 USING e2 ON tg2.id = e2.sid WHEN MATCHED THEN UPDATE "
                + "SET s = (SELECT label FROM lk WHERE lk.k = e2.sid); RETURN (SELECT LISTAGG(id || ':' || s, "
                + "',') WITHIN GROUP (ORDER BY id) FROM tg2); END; $$",
                "1:a,2:b"},
            {"EXECUTE IMMEDIATE $$ BEGIN CREATE OR REPLACE TABLE tg2(id INT, s STRING); INSERT INTO tg2 "
                + "VALUES (1,'a'),(2,'b'); MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED AND (SELECT "
                + "MAX(label) FROM lk WHERE lk.k = s2.sid) = 'one' THEN UPDATE SET s = 'm' WHEN NOT MATCHED AND"
                + " (SELECT MAX(label) FROM lk WHERE lk.k = s2.sid) = 'three' THEN INSERT VALUES (s2.sid, "
                + "(SELECT MAX(label) FROM lk WHERE lk.k = s2.sid)); RETURN (SELECT LISTAGG(id || ':' || s, "
                + "',') WITHIN GROUP (ORDER BY id) FROM tg2); END; $$",
                "1:m,2:b,3:three"},
            {"EXECUTE IMMEDIATE $$ BEGIN CREATE OR REPLACE TABLE tg2(id INT, s STRING); INSERT INTO tg2 "
                + "VALUES (1,'a'),(2,'b'); MERGE INTO tg2 t USING s2 s ON t.id = s.sid WHEN MATCHED THEN UPDATE"
                + " SET s = (SELECT MAX(label) FROM lk WHERE lk.k = t.id + s.sid); RETURN (SELECT LISTAGG(id ||"
                + " ':' || s, ',') WITHIN GROUP (ORDER BY id) FROM tg2); END; $$",
                "1:two,2:b"},
            {"EXECUTE IMMEDIATE $$ BEGIN CREATE OR REPLACE TABLE tg2(id INT, s STRING); INSERT INTO tg2 "
                + "VALUES (1,'a'),(2,'b'); MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED AND EXISTS "
                + "(SELECT 1 FROM lk WHERE lk.k = s2.sid) THEN UPDATE SET s = 'ex' WHEN NOT MATCHED AND s2.sid "
                + "IN (SELECT k FROM lk WHERE lk.label = 'three') THEN INSERT VALUES (s2.sid, 'in'); RETURN "
                + "(SELECT LISTAGG(id || ':' || s, ',') WITHIN GROUP (ORDER BY id) FROM tg2); END; $$",
                "1:ex,2:b,3:in"},
            {"EXECUTE IMMEDIATE $$ BEGIN CREATE OR REPLACE TABLE tg2(id INT, s STRING); INSERT INTO tg2 "
                + "VALUES (1,'a'),(2,'b'); MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED THEN UPDATE "
                + "SET s = (SELECT label FROM lk WHERE lk.k = 2) WHEN NOT MATCHED THEN INSERT VALUES (s2.sid, "
                + "(SELECT label FROM lk WHERE lk.k = 1)); RETURN (SELECT LISTAGG(id || ':' || s, ',') WITHIN "
                + "GROUP (ORDER BY id) FROM tg2); END; $$",
                "1:two,2:b,3:one"},
            {"EXECUTE IMMEDIATE $$ BEGIN CREATE OR REPLACE TABLE tg2(id INT, s STRING); INSERT INTO tg2 "
                + "VALUES (1,'a'),(2,'b'); MERGE INTO tg2 USING s2 ON tg2.id = s2.sid WHEN MATCHED THEN UPDATE "
                + "SET s = (SELECT COUNT(*) FROM lk WHERE lk.k >= tg2.id); RETURN (SELECT LISTAGG(id || ':' || "
                + "s, ',') WITHIN GROUP (ORDER BY id) FROM tg2); END; $$",
                "1:3,2:b"},
        });
    }
}
