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
 * ENCRYPT read out of a query the plan merges is one value with an equal call of the query over it, the select it is
 * read from having a FROM or none.
 */
public class EncryptThroughQueryTest extends MeasuredCellsTestSupport {

    @Test
    public void constantArguments() {
        engine.execute("CREATE OR REPLACE TABLE t1 (m VARCHAR, k VARCHAR)");
        engine.execute("INSERT INTO t1 VALUES ('msg', 'key'), ('msg', 'key'), ('x', 'y')");
        engine.execute("CREATE OR REPLACE VIEW v1 AS SELECT ENCRYPT('msg', 'key') AS x");
        assertCells(new String[][] {
            {"SELECT x = ENCRYPT('msg', 'key') FROM (SELECT ENCRYPT('msg', 'key') AS x)", "true"},
            {"WITH c AS (SELECT ENCRYPT('msg', 'key') AS x) SELECT x = ENCRYPT('msg', 'key') FROM c", "true"},
            {"SELECT x = ENCRYPT('msg', 'key') FROM v1", "true"},
            {"SELECT COUNT(DISTINCT TO_VARCHAR(a)) FROM (SELECT ENCRYPT('msg', 'key') AS a) x, t1 y", "3"},
        });
    }

    @Test
    public void columnArguments() {
        engine.execute("CREATE OR REPLACE TABLE t1 (m VARCHAR, k VARCHAR)");
        engine.execute("INSERT INTO t1 VALUES ('msg', 'key'), ('msg', 'key'), ('x', 'y')");
        engine.execute("CREATE OR REPLACE VIEW v2 AS SELECT m, k, ENCRYPT(m, k) AS x FROM t1");
        assertCells(new String[][] {
            {"SELECT COUNT_IF(x = ENCRYPT(m, k)) FROM (SELECT m, k, ENCRYPT(m, k) AS x FROM t1)", "3"},
            {"SELECT COUNT_IF(x = ENCRYPT(m, k)) FROM v2", "3"},
            {"SELECT ENCRYPT(m, k) = x FROM (SELECT m, k, ENCRYPT(m, k) AS x FROM t1 LIMIT 1)", "false", ENGINE_ONLY},
            {"SELECT TO_VARCHAR(DECRYPT(x, k), 'UTF-8') FROM v2 ORDER BY 1", "msg ;; msg ;; x", ENGINE_ONLY},
        });
    }
}
