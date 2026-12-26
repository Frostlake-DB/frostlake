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
 * A correlated subquery in a MERGE's SET is judged by what the statistics of the source say of its rows: a source
 * read as of a moment by the table's own, and a filter over a text column that holds one value by its text
 * statistics.
 */
public class CorrelatedMergeAndTextFilterTest extends MeasuredCellsTestSupport {

    @Test
    public void mergeSourcesOfOneRow() {
        engine.execute("CREATE TABLE lk (k INT, label VARCHAR)");
        engine.execute("INSERT INTO lk VALUES (1, 'one'), (2, 'two'), (3, 'three')");
        engine.execute("CREATE TABLE mdt (id INT, s VARCHAR)");
        engine.execute("INSERT INTO mdt VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        engine.execute("CREATE TABLE src1 (sid INT)");
        engine.execute("INSERT INTO src1 VALUES (1)");
        engine.execute("CREATE TABLE src2 (sid INT, o INT)");
        engine.execute("INSERT INTO src2 VALUES (1, 10), (3, 30)");
        assertAnswer("2",
            "MERGE INTO mdt USING (SELECT sid FROM src2) src ON mdt.id = src.sid WHEN MATCHED THEN UPDATE SET s = "
            + "(SELECT label FROM lk WHERE lk.k = src.sid AND lk.label = mdt.s)");
        assertAnswer("1|null ;; 2|b ;; 3|null",
            "SELECT * FROM mdt ORDER BY id");
        assertAnswer("1",
            "MERGE INTO mdt USING (SELECT sid FROM src1 AT(OFFSET => 0)) src ON mdt.id = src.sid WHEN MATCHED THEN "
            + "UPDATE SET s = (SELECT label FROM lk WHERE lk.k = src.sid)");
        assertAnswer("one",
            "SELECT s FROM mdt WHERE id = 1");
    }

    @Test
    public void sourceColumnsRenamed() {
        engine.execute("CREATE TABLE mdt (id INT, s VARCHAR)");
        engine.execute("INSERT INTO mdt VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        engine.execute("CREATE TABLE src2 (sid INT, o INT)");
        engine.execute("INSERT INTO src2 VALUES (1, 10), (3, 30)");
        assertAnswer("REFUSED Duplicate row detected during DML action | Row Values: [2, \"b\"]",
            "MERGE INTO mdt t USING (SELECT 2 sid, sid o FROM src2) src (o, sid) ON t.id = src.sid WHEN MATCHED THEN "
            + "UPDATE SET s = 'z'");
        assertAnswer("1|a ;; 2|b ;; 3|c",
            "SELECT * FROM mdt ORDER BY id");
    }
}
