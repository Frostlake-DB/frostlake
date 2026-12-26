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
 * The rows of the inner relation a correlated subquery's select item is computed over, told by the row that fails it:
 * a conversion or a division by zero of a row outside the correlation reaches the statement where the account
 * computes the item before the correlation decides.
 */
public class CorrelatedFaultReachTest extends MeasuredCellsTestSupport {

    @Test
    public void aSelectItemBesideAComparison() {
        engine.execute("CREATE TABLE ka (id INT, v INT, w INT, s VARCHAR)");
        engine.execute("INSERT INTO ka VALUES (1, 1, 10, '1'), (2, 2, 20, '2'), (3, 0, 30, 'x'), (NULL, 1, 10, NULL), (4, 2, "
            + "NULL, '4'), (5, 0, 30, '5.0')");
        engine.execute("CREATE TABLE kz (k INT, j INT, z INT, t VARCHAR)");
        engine.execute("INSERT INTO kz VALUES (1, 5, 1, '1'), (2, 25, 5, '2'), (9, 5, 0, 'x')");
        engine.execute("CREATE TABLE ky (k INT, j INT, z INT, t VARCHAR)");
        engine.execute("INSERT INTO ky VALUES (1, 5, 1, '1'), (2, 25, 0, 'x'), (9, 5, 2, '9')");
        engine.execute("CREATE TABLE kp (k INT, j INT, j2 INT, z INT)");
        engine.execute("INSERT INTO kp VALUES (1, 4, 15, 1), (2, 0, 0, 0)");
        engine.execute("CREATE TABLE ky5 (k INT, j INT, z INT)");
        engine.execute("INSERT INTO ky5 VALUES (1, 5, 1), (2, 25, 0), (9, 50, 2)");
        assertAnswer("REFUSED Division by zero",
            "SELECT id, w NOT IN (SELECT b.j FROM kz b WHERE b.k = a.id AND b.j / b.z > a.v) FROM ka a WHERE id = 1");
        assertAnswer("1|10.000000 ;; 2|2.000000",
            "SELECT id, (SELECT MAX(10 / b.z) FROM kz b WHERE b.k = a.id AND b.j > a.v) FROM ka a WHERE id IN (1, 2) "
            + "ORDER BY id");
        assertEngineAnswer("1|1 ;; 2|2",
            "SELECT id, (SELECT MAX(b.t::INT) FROM kz b WHERE b.k = a.id AND b.j > a.v) FROM ka a WHERE a.id IN (1, "
            + "2) ORDER BY id");
        assertAnswer("1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false ;; null|false",
            "SELECT id, w IN (SELECT 10 / b.z FROM kz b WHERE b.k = a.id AND b.j = a.v + 100) FROM ka a ORDER BY id");
        assertAnswer("0",
            "SELECT COUNT((SELECT MAX(10 / b.z) FROM kz b WHERE b.k = a.id AND b.j > a.v + 30)) FROM ka a");
        assertAnswer("1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false ;; null|false",
            "SELECT id, w IN (SELECT 10 / b.z FROM ky b WHERE b.k = a.id AND b.j = a.v + 100) FROM ka a ORDER BY id");
        assertAnswer("REFUSED Division by zero",
            "SELECT COUNT((SELECT MAX(10 / b.z) FROM kp b WHERE b.k = a.id AND b.j > a.v + 3 AND b.j2 > a.w)) FROM "
            + "ka a");
        assertAnswer("REFUSED Division by zero",
            "SELECT COUNT((SELECT MAX(10 / b.z) FROM ky5 b WHERE b.k = a.id AND b.j > a.v + 30)) FROM ka a");
    }
}
