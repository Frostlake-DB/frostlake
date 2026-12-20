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

/**
 * A column's statistics, which a table keeps until its next write, follow every change of its rows: the storage width
 * SYSTEM$TYPEOF tells is that of the widest value the reading statement's table holds.
 */
public class KeptColumnStatisticsTest extends BaseDatabaseTest {

    @BeforeEach
    public void createTable() {
        engine.execute("CREATE TABLE t (x INT, n INT)");
        engine.execute("INSERT INTO t VALUES (7, 1)");
        assertWidth("SB1");
    }

    private void assertWidth(final String width) {
        for (int i = 0; i < 2; i++) {
            assertEquals("NUMBER(38,0)[" + width + "]",
                String.valueOf(engine.executeQuery("SELECT SYSTEM$TYPEOF(n) FROM t LIMIT 1").getRows().get(0)
                    .getValue(0)));
        }
    }

    @Test
    public void everyWriteMovesThem() {
        engine.execute("INSERT INTO t VALUES (8, 1000)");
        assertWidth("SB2");
        engine.execute("UPDATE t SET n = 100000 WHERE n = 1000");
        assertWidth("SB4");
        engine.execute("DELETE FROM t WHERE n = 100000");
        assertWidth("SB1");
        engine.execute("TRUNCATE TABLE t");
        engine.execute("INSERT INTO t VALUES (9, 1000)");
        assertWidth("SB2");
    }

    @Test
    public void aTransactionReadsItsOwnAndALeftOneTheTables() {
        engine.execute("BEGIN");
        assertWidth("SB1");
        engine.execute("INSERT INTO t VALUES (8, 100000)");
        assertWidth("SB4");
        engine.execute("ROLLBACK");
        assertWidth("SB1");
    }

    @Test
    public void aColumnIsFoundWhereItStandsNow() {
        engine.execute("INSERT INTO t VALUES (8, 100000)");
        assertWidth("SB4");
        engine.execute("ALTER TABLE t DROP COLUMN x");
        assertWidth("SB4");
        engine.execute("CREATE OR REPLACE TABLE t (x INT, n INT)");
        engine.execute("INSERT INTO t VALUES (100000, 1)");
        assertWidth("SB1");
    }
}
