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
 * A new object needs the CREATE privilege of its kind on the schema, whichever statement makes it - a clone and an
 * external function among them - and a replacement the ownership of what it replaces. The role holds everything else
 * the statement asks. Engine only: the live account allows no CREATE ROLE or GRANT.
 */
public class CreatePrivilegeByKindAndCloneTest extends UnprivilegedRoleTestSupport {

    private static final String EXTERNAL = "EXTERNAL FUNCTION ef() RETURNS VARIANT API_INTEGRATION = api AS "
        + "'https://a1.execute-api.us-east-1.amazonaws.com/p'";

    /** The kind, the statement that makes one and the query that lists it. */
    private static final String[][] CREATED = {
        {"STREAM", "CREATE STREAM nst CLONE st", "SHOW STREAMS LIKE 'NST'"},
        {"DYNAMIC TABLE", "CREATE DYNAMIC TABLE ndt CLONE dt", "SHOW DYNAMIC TABLES LIKE 'NDT'"},
        {"TASK", "CREATE TASK n CLONE k", "SHOW TASKS LIKE 'N'"},
        {"FILE FORMAT", "CREATE FILE FORMAT n CLONE ff", "SHOW FILE FORMATS LIKE 'N'"},
        {"STAGE", "CREATE STAGE n CLONE sg", "SHOW STAGES LIKE 'N'"},
        {"CONTACT", "CREATE CONTACT n URL = 'https://example.com'", "SHOW CONTACTS LIKE 'N'"},
        {"SEMANTIC VIEW", "CREATE SEMANTIC VIEW nsv TABLES (t PRIMARY KEY (a)) METRICS (t.m AS COUNT(a))",
            "SHOW SEMANTIC VIEWS LIKE 'NSV'"},
        {"CORTEX SEARCH SERVICE",
            "CREATE CORTEX SEARCH SERVICE n ON b WAREHOUSE = compute_wh TARGET_LAG = '1 day' AS SELECT b FROM t",
            "SHOW CORTEX SEARCH SERVICES LIKE 'N'"},
        {"FUNCTION", "CREATE " + EXTERNAL, "SHOW USER FUNCTIONS LIKE 'EF'"},
    };

    @BeforeEach
    public void createSources() {
        prepare("CREATE TABLE t (a INT, b VARCHAR)", "CREATE STREAM st ON TABLE t",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 day' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "CREATE TASK k SCHEDULE = '60 MINUTE' AS SELECT 1", "CREATE FILE FORMAT ff TYPE = CSV",
            "CREATE STAGE sg URL = 's3://bucket/one/'",
            "CREATE API INTEGRATION api API_PROVIDER = aws_api_gateway API_AWS_ROLE_ARN = 'arn:aws:iam::1:role/r' "
                + "API_ALLOWED_PREFIXES = ('https://a1.execute-api.us-east-1.amazonaws.com/') ENABLED = TRUE",
            "GRANT SELECT ON TABLE t TO ROLE r1", "GRANT OWNERSHIP ON STREAM st TO ROLE r1",
            "GRANT OWNERSHIP ON DYNAMIC TABLE dt TO ROLE r1", "GRANT OWNERSHIP ON TASK k TO ROLE r1",
            "GRANT USAGE ON FILE FORMAT ff TO ROLE r1", "GRANT USAGE ON STAGE sg TO ROLE r1",
            "GRANT USAGE ON INTEGRATION api TO ROLE r1", "GRANT USAGE ON WAREHOUSE compute_wh TO ROLE r1");
    }

    @Test
    public void eachKindAsksForItsOwnPrivilegeOnTheSchema() {
        for (final String[] cell : CREATED) {
            assertNeeds("CREATE " + cell[0], "SCHEMA", "S", "D.S", cell[1]);
            asSystem();
            assertEquals(0, query(cell[2]).getRows().size(), cell[1]);
            prepare("GRANT CREATE " + cell[0] + " ON SCHEMA d.s TO ROLE r1");
            run(cell[1]);
            assertEquals(1, query(cell[2]).getRows().size(), cell[1]);
        }
    }

    @Test
    public void aCloneReplacesWhatTheRoleOwns() {
        prepare("CREATE TASK ok SCHEDULE = '61 MINUTE' AS SELECT 2", "CREATE FILE FORMAT okf TYPE = JSON",
            "CREATE STAGE oks URL = 's3://bucket/two/'", "GRANT MONITOR ON TASK ok TO ROLE r1",
            "GRANT USAGE ON FILE FORMAT okf TO ROLE r1", "GRANT USAGE ON STAGE oks TO ROLE r1",
            "GRANT CREATE TASK, CREATE FILE FORMAT, CREATE STAGE ON SCHEMA d.s TO ROLE r1");
        final String[][] cells = {{"TASK", "OK", "k"}, {"FILE FORMAT", "OKF", "ff"}, {"STAGE", "OKS", "sg"}};
        for (final String[] cell : cells) {
            final String sql = "CREATE OR REPLACE " + cell[0] + " " + cell[1] + " CLONE " + cell[2];
            assertNeeds("OWNERSHIP", cell[0].replace(' ', '_'), cell[0], cell[1], "D.S." + cell[1], sql);
            prepare("GRANT OWNERSHIP ON " + cell[0] + " " + cell[1] + " TO ROLE r1 COPY CURRENT GRANTS");
            run(sql);
        }
    }

    @Test
    public void aViewWithAPolicyOnItsColumnAsksApplyOnThePolicy() {
        prepare("CREATE PROJECTION POLICY pp AS () RETURNS PROJECTION_CONSTRAINT -> "
            + "PROJECTION_CONSTRAINT(ALLOW => TRUE)", "GRANT CREATE VIEW ON SCHEMA d.s TO ROLE r1");
        final String sql = "CREATE VIEW n (a PROJECTION POLICY pp) AS SELECT a FROM t";
        assertHidden("Projection policy", "POLICY", "D.S.PP", sql);
        assertEquals(0, query("SHOW VIEWS LIKE 'N'").getRows().size());
        prepare("GRANT APPLY ON PROJECTION POLICY pp TO ROLE r1");
        run(sql);
        assertEquals(1, query("SHOW VIEWS LIKE 'N'").getRows().size());
    }

    @Test
    public void aPipeAsksInsertOnTheTableItLoads() {
        prepare("CREATE STAGE loaded", "CREATE TABLE target (a INT)", "GRANT READ ON STAGE loaded TO ROLE r1",
            "GRANT CREATE PIPE ON SCHEMA d.s TO ROLE r1", "GRANT SELECT ON TABLE target TO ROLE r1");
        final String sql = "CREATE PIPE n AS COPY INTO target FROM @loaded";
        assertNeeds("INSERT", "TABLE", "TARGET", "D.S.TARGET", sql);
        prepare("REVOKE SELECT ON TABLE target FROM ROLE r1", "GRANT INSERT ON TABLE target TO ROLE r1");
        assertNeeds("SELECT", "TABLE", "TARGET", "D.S.TARGET", sql);
        assertEquals(0, query("SHOW PIPES").getRows().size());
        prepare("GRANT SELECT ON TABLE target TO ROLE r1");
        run(sql);
        assertEquals(1, query("SHOW PIPES").getRows().size());
    }

    @Test
    public void aStreamOnAnUntrackedViewAsksToTrackIt() {
        prepare("ALTER TABLE t SET CHANGE_TRACKING = TRUE", "CREATE VIEW v AS SELECT a FROM t",
            "GRANT SELECT ON VIEW v TO ROLE r1", "GRANT CREATE STREAM ON SCHEMA d.s TO ROLE r1");
        final String sql = "CREATE STREAM n ON VIEW v";
        assertEquals("SQL access control error:\nInsufficient privileges to operate on stream source without "
            + "CHANGE_TRACKING enabled 'V'. Your primary role R1 must have MODIFY granted on TABLE D.S.V.",
            refusal(sql));
        prepare("ALTER VIEW v SET CHANGE_TRACKING = TRUE");
        run(sql);
        assertEquals(1, query("SHOW STREAMS LIKE 'N'").getRows().size());
    }

    /** ALTER MATERIALIZED VIEW reaches a table of that name, whose change asks MODIFY all the same. */
    @Test
    public void aTableAlteredAsAMaterializedViewAsksModifyOnIt() {
        assertNeeds("MODIFY", "TABLE", "T", "D.S.T", "ALTER MATERIALIZED VIEW t SET SECURE");
        prepare("GRANT MODIFY ON TABLE t TO ROLE r1");
        run("ALTER MATERIALIZED VIEW t SET SECURE");
    }
}
