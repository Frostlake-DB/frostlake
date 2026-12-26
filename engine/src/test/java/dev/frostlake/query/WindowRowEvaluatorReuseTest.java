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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A window computation reads all its rows with one evaluator, also where a value it reads runs a window itself. */
public class WindowRowEvaluatorReuseTest extends BaseDatabaseTest {

    @BeforeEach
    public void createTable() {
        engine.execute("CREATE TABLE t (k INT, v INT)");
        engine.execute("INSERT INTO t VALUES (1, 10), (2, 20), (3, 30), (4, 40)");
    }

    private void assertAnswer(final String expected, final String sql) {
        assertEquals(expected, String.valueOf(engine.executeQuery(sql).getRows().get(0).getValue(0)), sql);
    }

    @Test
    public void aWindowWithinAReadValueKeepsTheRow() {
        assertAnswer("1:100:1,2:100:2,3:100:3,4:100:4", "SELECT LISTAGG(k || ':' || s || ':' || r, ',') WITHIN GROUP "
            + "(ORDER BY k) FROM (SELECT k, (SELECT MAX(w) FROM (SELECT SUM(v) OVER () w FROM t)) s, "
            + "ROW_NUMBER() OVER (ORDER BY (SELECT MAX(w) FROM (SELECT SUM(v) OVER () w FROM t)) + k) r FROM t)");
    }

    @Test
    public void aValueCarriedFromTheRowIsItsOwn() {
        assertAnswer("1:10,2:30,3:60,4:100", "SELECT LISTAGG(k || ':' || s, ',') WITHIN GROUP (ORDER BY k) FROM "
            + "(SELECT k, k * 10 d, SUM(d) OVER (ORDER BY k) s FROM t)");
    }

    @Test
    public void aStatementReadsTheRowsOfItsTime() {
        final String total = "SELECT MAX(s) FROM (SELECT (SELECT SUM(v) FROM t) s, ROW_NUMBER() OVER (ORDER BY k) r "
            + "FROM t)";
        assertAnswer("100", total);
        engine.execute("INSERT INTO t VALUES (5, 50)");
        assertAnswer("150", total);
    }
}
