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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Two dynamic tables are swapped by a role that owns both. A schema is cloned with USAGE on it. A stream on a view
 * that reads another view asks that the role may start change tracking on each view not yet tracked.
 */
public class SwapCloneAndViewStreamPrivilegeTest extends UnprivilegedRoleTestSupport {

    @Test
    public void dynamicTablesAreSwappedByARoleThatOwnsBoth() {
        prepare("CREATE TABLE t (a INT)", "INSERT INTO t VALUES (1)",
            "CREATE DYNAMIC TABLE other TARGET_LAG = '1 minute' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "CREATE DYNAMIC TABLE own TARGET_LAG = '1 minute' WAREHOUSE = compute_wh AS SELECT a + 1 AS a FROM t",
            "GRANT OWNERSHIP ON DYNAMIC TABLE own TO ROLE r1", "GRANT SELECT ON TABLE t TO ROLE r1");
        final String[] swaps = {"ALTER DYNAMIC TABLE own SWAP WITH other", "ALTER DYNAMIC TABLE other SWAP WITH own"};
        for (final String sql : swaps) {
            assertHidden("Dynamic table", "TABLE", "D.S.OTHER", sql);
        }
        prepare("GRANT MONITOR ON DYNAMIC TABLE other TO ROLE r1");
        for (final String sql : swaps) {
            assertNeeds("OWNERSHIP", "DYNAMIC_TABLE", "OTHER", "D.S.OTHER", sql);
        }
        asSystem();
        assertEquals("1", scalar("SELECT a FROM other"));
        prepare("GRANT OWNERSHIP ON DYNAMIC TABLE other TO ROLE r1 REVOKE CURRENT GRANTS");
        assertEquals("2", scalar("SELECT a FROM own"));
        run(swaps[0]);
        assertEquals("2", scalar("SELECT a FROM other"));
        assertEquals("1", scalar("SELECT a FROM own"));
        run(swaps[1]);
        assertEquals("1", scalar("SELECT a FROM other"));
        assertEquals("2", scalar("SELECT a FROM own"));
    }

    @Test
    public void aSchemaIsClonedWithUsageOnIt() {
        prepare("CREATE SCHEMA d.o", "USE SCHEMA d.s", "GRANT CREATE SCHEMA ON DATABASE d TO ROLE r1");
        final String sql = "CREATE SCHEMA d.c CLONE d.o";
        assertEquals("SQL compilation error:\nSchema 'D.O' does not exist or not authorized. Your primary role R1 must "
            + "have USAGE or any other privilege granted on SCHEMA D.O.", refusal(sql));
        prepare("GRANT MONITOR ON SCHEMA d.o TO ROLE r1");
        assertNeeds("USAGE", "SCHEMA", "O", "D.O", sql);
        assertEquals(0, query("SHOW SCHEMAS LIKE 'C' IN DATABASE d").getRows().size());
        prepare("GRANT USAGE ON SCHEMA d.o TO ROLE r1");
        run(sql);
        assertEquals(1, query("SHOW SCHEMAS LIKE 'C' IN DATABASE d").getRows().size());
    }

    @Test
    public void aStreamOnAViewAsksToTrackEveryViewBelowIt() {
        prepare("CREATE TABLE t (a INT)", "CREATE VIEW inner_v AS SELECT a FROM t",
            "CREATE VIEW outer_v AS SELECT a FROM inner_v", "GRANT CREATE STREAM ON SCHEMA d.s TO ROLE r1",
            "GRANT SELECT ON VIEW outer_v TO ROLE r1", "GRANT SELECT ON VIEW inner_v TO ROLE r1",
            "GRANT SELECT ON TABLE t TO ROLE r1", "ALTER VIEW outer_v SET CHANGE_TRACKING = TRUE");
        final String sql = "CREATE STREAM st ON VIEW outer_v";
        assertEquals("SQL access control error:\nInsufficient privileges to operate on stream source without "
            + "CHANGE_TRACKING enabled 'INNER_V'. Your primary role R1 must have MODIFY granted on TABLE D.S.INNER_V.",
            refusal(sql));
        assertEquals(0, query("SHOW STREAMS LIKE 'ST'").getRows().size());
        prepare("ALTER VIEW inner_v SET CHANGE_TRACKING = TRUE");
        run(sql, "SELECT a FROM st");
    }
}
