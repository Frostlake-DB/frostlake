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

package dev.frostlake.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Reading a dynamic table needs SELECT on it, however the query reaches it, as reading a table does (documented);
 * MONITOR and OPERATE read none of its rows. A view over it reads it with the view owner's rights.
 */
public class DynamicTableReadPrivilegeTest extends UnprivilegedRoleTestSupport {

    private static final String[] READS = {
        "SELECT * FROM dt",
        "SELECT COUNT(*) FROM dt",
        "SELECT 1 FROM dt",
        "SELECT * FROM d.s.dt",
        "SELECT * FROM dt AS x",
        "SELECT * FROM IDENTIFIER('dt')",
        "SELECT * FROM TABLE('dt')",
        "SELECT * FROM IDENTIFIER('dt') AT(OFFSET => 0)",
        "SELECT * FROM dt AT(OFFSET => 0)",
        "SELECT x.a FROM mine x JOIN dt y ON x.a = y.a",
        "SELECT x.a FROM mine x, dt y",
        "SELECT x.a FROM mine x LEFT JOIN dt y ON x.a = y.a",
        "WITH c AS (SELECT a FROM dt) SELECT * FROM c",
        "SELECT a FROM mine WHERE a IN (SELECT a FROM dt)",
        "SELECT (SELECT MAX(a) FROM dt)",
        "SELECT a FROM mine UNION ALL SELECT a FROM dt",
        "CREATE TABLE copied AS SELECT * FROM dt",
        "INSERT INTO mine SELECT a FROM dt",
        "MERGE INTO mine USING (SELECT a FROM dt) dt ON mine.a = dt.a WHEN NOT MATCHED THEN INSERT (a) VALUES (dt.a)",
        "MERGE INTO mine USING dt ON mine.a = dt.a WHEN NOT MATCHED THEN INSERT (a) VALUES (dt.a)",
        "MERGE INTO mine USING d.s.dt AS x ON mine.a = x.a WHEN NOT MATCHED THEN INSERT (a) VALUES (x.a)",
        "UPDATE mine SET a = dt.a FROM dt",
        "DELETE FROM mine USING dt WHERE mine.a = dt.a",
        "CREATE VIEW seen AS SELECT * FROM dt",
    };

    @BeforeEach
    public void createTables() {
        run("CREATE TABLE base (a INT)", "INSERT INTO base VALUES (1), (2)",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = compute_wh AS SELECT a FROM base",
            "GRANT CREATE TABLE, CREATE VIEW ON SCHEMA d.s TO ROLE r1");
        as("R1");
        run("CREATE TABLE mine (a INT)", "INSERT INTO mine VALUES (1)");
    }

    @Test
    public void everyReadAsksSelect() {
        assertHidden("Object", "TABLE", "DT", "SELECT * FROM dt");
        prepare("GRANT MONITOR ON DYNAMIC TABLE dt TO ROLE r1");
        for (final String sql : READS) {
            assertNeeds("SELECT", "DYNAMIC_TABLE", "DT", "D.S.DT", sql);
        }
        assertEquals("1", scalar("SELECT COUNT(*) FROM mine"));
    }

    @Test
    public void monitorAndOperateReadNoRow() {
        prepare("GRANT MONITOR, OPERATE ON DYNAMIC TABLE dt TO ROLE r1");
        assertNeeds("SELECT", "DYNAMIC_TABLE", "DT", "D.S.DT", "SELECT * FROM dt");
    }

    @Test
    public void selectLetsEveryReadBy() {
        prepare("GRANT SELECT ON DYNAMIC TABLE dt TO ROLE r1");
        for (final String sql : READS) {
            run(sql);
        }
        assertEquals("2", scalar("SELECT COUNT(*) FROM copied"));
    }

    @Test
    public void aViewReadsItWithItsOwnersRights() {
        prepare("CREATE VIEW v AS SELECT a FROM dt", "GRANT SELECT ON VIEW v TO ROLE r1");
        assertEquals("2", scalar("SELECT COUNT(*) FROM v"));
        assertHidden("Object", "TABLE", "DT", "SELECT * FROM dt");
    }

    @Test
    public void aRoleThatInheritsTheOwnersReadsIt() {
        prepare("CREATE ROLE owning", "GRANT OWNERSHIP ON DYNAMIC TABLE dt TO ROLE owning",
            "GRANT ROLE owning TO ROLE r1");
        assertEquals("2", scalar("SELECT COUNT(*) FROM dt"));
    }
}
