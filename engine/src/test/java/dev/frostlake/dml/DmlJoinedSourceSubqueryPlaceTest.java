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

import dev.frostlake.AnyCorrelatedSubqueries;
import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A correlated subquery in an UPDATE ... FROM or a DELETE ... USING, in the SET list or in the WHERE, is computed for
 * each row it is asked for, as in the single-table statements and in MERGE: a value's subquery gives the one row it
 * answers, and one answering several rows fails the statement, {@code SUBQUERY EXECUTION ERROR: Produced more than one
 * row}. The answers are the engine's own.
 */
@AnyCorrelatedSubqueries
public class DmlJoinedSourceSubqueryPlaceTest extends MeasuredCellsTestSupport {

    @Test
    public void setAndWherePlaces() {
        engine.execute("CREATE TABLE tg(id INT, s STRING)");
        engine.execute("INSERT INTO tg VALUES (1,'a'),(2,'b'),(3,'c')");
        engine.execute("CREATE TABLE lk(k INT, label STRING)");
        engine.execute("INSERT INTO lk VALUES (1,'one'),(3,'three'),(3,'drei')");
        engine.execute("CREATE TABLE s2(sid INT, x STRING)");
        engine.execute("INSERT INTO s2 VALUES (1,'one'),(2,'two'),(3,'three')");
        assertCells(new String[][] {
            {"UPDATE tg FROM s2 SET s = (SELECT label FROM lk WHERE lk.k = s2.sid) WHERE tg.id = s2.sid",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg SET s = (SELECT label FROM lk WHERE lk.k = tg.id)",
                "REFUSED DML operation to table TG failed on column S with error: SUBQUERY EXECUTION "
                + "ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = (SELECT label FROM lk WHERE lk.k = tg.id) WHERE tg.id = s2.sid",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg FROM s2\n  SET s = 'z',\n      id = (SELECT k FROM lk WHERE lk.label = s2.x)\n "
                + "WHERE tg.id = s2.sid",
                "3|0", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = UPPER((SELECT label FROM lk WHERE lk.k = s2.sid)) WHERE tg.id = "
                + "s2.sid",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = ((SELECT label FROM lk WHERE lk.k = s2.sid)) WHERE tg.id = s2.sid",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = 'q' WHERE tg.s = (SELECT label FROM lk WHERE lk.k = s2.sid)",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg SET s = 'q' WHERE tg.s = (SELECT label FROM lk WHERE lk.k = tg.id)",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg t FROM s2 s SET s = (SELECT label FROM lk WHERE lk.k = s.sid) WHERE t.id = s.sid",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = (WITH c AS (SELECT 1 one) SELECT label FROM lk WHERE lk.k = "
                + "s2.sid) WHERE tg.id = s2.sid",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg FROM (SELECT * FROM s2) v SET s = (SELECT label FROM lk WHERE lk.k = v.sid) WHERE "
                + "tg.id = v.sid",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"UPDATE tg FROM s2, lk l2 SET s = (SELECT label FROM lk WHERE lk.k = l2.k) WHERE tg.id = "
                + "s2.sid",
                "2|2", ENGINE_ONLY},
            {"DELETE FROM tg USING s2 WHERE tg.s = (SELECT label FROM lk WHERE lk.k = s2.sid)",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"DELETE FROM tg WHERE tg.s = (SELECT label FROM lk WHERE lk.k = tg.id)",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"DELETE FROM tg USING s2\n WHERE tg.id = s2.sid\n   AND tg.s = (SELECT label FROM lk WHERE "
                + "lk.k = s2.sid)",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"DELETE FROM tg t USING s2 s WHERE t.s = (SELECT label FROM lk WHERE lk.k = s.sid)",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"MERGE INTO tg USING s2 ON tg.id = s2.sid WHEN MATCHED THEN UPDATE SET s = (SELECT label FROM"
                + " lk WHERE lk.k = s2.sid)",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"MERGE INTO tg\nUSING s2 ON tg.id = s2.sid\nWHEN MATCHED THEN UPDATE SET s = (SELECT label "
                + "FROM lk WHERE lk.k = s2.sid)",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row", ENGINE_ONLY},
            {"MERGE INTO tg USING (SELECT * FROM s2) v ON tg.id = v.sid WHEN NOT MATCHED THEN INSERT "
                + "VALUES (v.sid, (SELECT label FROM lk WHERE lk.k = v.sid))",
                "1", ENGINE_ONLY},
        });
    }

    @Test
    public void predicatesAndShapes() {
        engine.execute("CREATE TABLE tg(id INT, s STRING)");
        engine.execute("INSERT INTO tg VALUES (1,'a'),(2,'b'),(3,'c')");
        engine.execute("CREATE TABLE lk(k INT, label STRING)");
        engine.execute("INSERT INTO lk VALUES (1,'one'),(3,'three'),(3,'drei')");
        engine.execute("CREATE TABLE s2(sid INT, x STRING)");
        engine.execute("INSERT INTO s2 VALUES (1,'one'),(2,'two'),(3,'three')");
        assertCells(new String[][] {
            {"UPDATE tg FROM s2 SET s = 'q' WHERE tg.id = s2.sid AND EXISTS (SELECT 1 FROM lk WHERE lk.k ="
                + " s2.sid LIMIT 1)",
                "2|0", ENGINE_ONLY},
            {"DELETE FROM tg USING s2 WHERE tg.id = s2.sid AND EXISTS (SELECT 1 FROM lk WHERE lk.k = "
                + "s2.sid LIMIT 1)",
                "2", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = 'q' WHERE\n  tg.id = s2.sid AND tg.s = (SELECT label FROM lk WHERE"
                + " lk.k = s2.sid)",
                "0|0", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = 'q' WHERE tg.id = s2.sid\n  AND tg.s = (SELECT label FROM lk WHERE"
                + " lk.k = s2.sid)",
                "0|0", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = 'q', id = id + (SELECT k FROM lk WHERE lk.label = s2.x) WHERE "
                + "tg.id = s2.sid",
                "1|0", ENGINE_ONLY},
            {"UPDATE tg FROM s2 SET s = (SELECT label FROM lk WHERE lk.k = s2.sid) WHERE tg.id = s2.sid "
                + "AND tg.s = (SELECT label FROM lk WHERE lk.k = s2.sid)",
                "0|0", ENGINE_ONLY},
            {"UPDATE tg FROM s2 JOIN lk l2 ON l2.k = s2.sid SET s = (SELECT label FROM lk WHERE lk.k = "
                + "l2.k) WHERE tg.id = s2.sid",
                "0|0", ENGINE_ONLY},
        });
    }
}
