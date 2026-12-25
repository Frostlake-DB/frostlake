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

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * COMMENT ON asks what the ALTER that sets the same comment asks: MODIFY on the object, or OWNERSHIP of a view, a
 * policy, a task and a semantic view, a stage's, a sequence's and a file format's refusal naming no privilege. Dropping
 * a join, an aggregation or a projection policy and a semantic view needs OWNERSHIP, as dropping any other object does.
 */
public class CommentAndPolicyDropPrivilegeTest extends UnprivilegedRoleTestSupport {

    /** The kind as COMMENT ON writes it, its CREATE's words after the name, the refusal's kind and its granted kind. */
    private static final String[][] MODIFIED = {
        {"STAGE", "", "STAGE", "STAGE", "READ"},
        {"SEQUENCE", "", "SEQUENCE", "SEQUENCE", "USAGE"},
        {"FILE FORMAT", "TYPE = CSV", "FILE_FORMAT", "FILE FORMAT", "USAGE"},
        {"STREAM", "ON TABLE t", "STREAM", "STREAM", "SELECT"},
        {"PIPE", "AS COPY INTO t FROM @%t", "PIPE", "PIPE", "MONITOR"},
        {"DYNAMIC TABLE", "TARGET_LAG = '1 minute' WAREHOUSE = compute_wh AS SELECT a FROM t", "DYNAMIC TABLE",
            "TABLE", "MONITOR"},
    };

    /** The kinds whose comment only their owner sets, as {@link #MODIFIED} has them. */
    private static final String[][] OWNED = {
        {"VIEW", "AS SELECT a FROM t", "VIEW", "TABLE", "MODIFY"},
        {"MASKING POLICY", "AS (v INT) RETURNS INT -> v", "MASKING_POLICY", "POLICY", "APPLY"},
        {"ROW ACCESS POLICY", "AS (v INT) RETURNS BOOLEAN -> TRUE", "ROW_ACCESS_POLICY", "POLICY", "APPLY"},
        {"JOIN POLICY", "AS () RETURNS JOIN_CONSTRAINT -> JOIN_CONSTRAINT(JOIN_REQUIRED => FALSE)", "JOIN_POLICY",
            "POLICY", "APPLY"},
        {"AGGREGATION POLICY", "AS () RETURNS AGGREGATION_CONSTRAINT -> NO_AGGREGATION_CONSTRAINT()",
            "AGGREGATION_POLICY", "POLICY", "APPLY"},
        {"PROJECTION POLICY", "AS () RETURNS PROJECTION_CONSTRAINT -> PROJECTION_CONSTRAINT(ALLOW => TRUE)",
            "PROJECTION_POLICY", "POLICY", "APPLY"},
        {"PRIVACY POLICY", "AS () RETURNS PRIVACY_BUDGET -> NO_PRIVACY_POLICY()", "PRIVACY_POLICY", "POLICY", "APPLY"},
    };

    /** The kinds whose comment is refused with no privilege named. */
    private static final List<String> UNHINTED = List.of("STAGE", "SEQUENCE", "FILE_FORMAT");

    private static final String[][] DROPPED = {
        {"JOIN POLICY", "AS () RETURNS JOIN_CONSTRAINT -> JOIN_CONSTRAINT(JOIN_REQUIRED => FALSE)", "JOIN_POLICY",
            "POLICY"},
        {"AGGREGATION POLICY", "AS () RETURNS AGGREGATION_CONSTRAINT -> NO_AGGREGATION_CONSTRAINT()",
            "AGGREGATION_POLICY", "POLICY"},
        {"PROJECTION POLICY", "AS () RETURNS PROJECTION_CONSTRAINT -> PROJECTION_CONSTRAINT(ALLOW => TRUE)",
            "PROJECTION_POLICY", "POLICY"},
        {"SEMANTIC VIEW", "TABLES (t PRIMARY KEY (a)) METRICS (t.m AS COUNT(a))", "SEMANTIC_VIEW", "SEMANTIC VIEW"},
    };

    /** Another privilege on the object makes it known, and the refusal then names the one the statement needs. */
    private void assertRefused(final String privilege, final String[] kind, final String known, final String sql) {
        // A semantic view that is not there is a "Semantic View", both words capital.
        assertHidden("SEMANTIC VIEW".equals(kind[0]) ? "Semantic View"
            : kind[0].charAt(0) + kind[0].substring(1).toLowerCase(Locale.ROOT), kind[3], "D.S.O", sql);
        if (known != null) {
            prepare("GRANT " + known + " ON " + kind[0] + " o TO ROLE r1");
            assertNeeds(privilege, kind[2], kind[3], "O", "D.S.O", sql);
        }
    }

    @Test
    public void aCommentAsksModify() {
        prepare("CREATE TABLE t (a INT)");
        for (final String[] kind : MODIFIED) {
            prepare("CREATE " + kind[0] + " o " + kind[1]);
            final String sql = "COMMENT ON " + kind[0] + " o IS 'c'";
            if (UNHINTED.contains(kind[2])) {
                assertRefused("MODIFY", kind, null, sql);
                prepare("GRANT " + kind[4] + " ON " + kind[0] + " o TO ROLE r1");
                assertEquals("SQL access control error:\nInsufficient privileges to operate on "
                    + kind[2].toLowerCase(Locale.ROOT) + " 'O'.", refusal(sql), sql);
            } else {
                assertRefused("MODIFY", kind, kind[4], sql);
            }
            asSystem();
            run("COMMENT ON " + kind[0] + " o IS 'c'", "DROP " + kind[0] + " o");
        }
    }

    @Test
    public void aViewsAndAPolicysCommentAsksOwnershipAsItsAlterDoes() {
        prepare("CREATE TABLE t (a INT)");
        for (final String[] kind : OWNED) {
            prepare("CREATE " + kind[0] + " o " + kind[1]);
            final String sql = "COMMENT ON " + kind[0] + " o IS 'c'";
            assertRefused("OWNERSHIP", kind, kind[4], sql);
            assertEquals(refusal("ALTER " + kind[0] + " o SET COMMENT = 'c'"), refusal(sql), sql);
            prepare("GRANT OWNERSHIP ON " + kind[0] + " o TO ROLE r1 REVOKE CURRENT GRANTS");
            run(sql, "DROP " + kind[0] + " o");
        }
    }

    @Test
    public void aRoutinesATasksAndAContainersCommentAsksToo() {
        prepare("CREATE FUNCTION f() RETURNS INT AS '1'",
            "CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'",
            "CREATE TASK k SCHEDULE = '60 MINUTE' AS SELECT 1", "CREATE WAREHOUSE w");
        assertHidden("Function", "FUNCTION", "D.S.F", "COMMENT ON FUNCTION f() IS 'c'");
        assertHidden("Procedure", "PROCEDURE", "D.S.P", "COMMENT ON PROCEDURE p() IS 'c'");
        assertHidden("Task", "TASK", "D.S.K", "COMMENT ON TASK k IS 'c'");
        prepare("GRANT USAGE ON FUNCTION f() TO ROLE r1", "GRANT USAGE ON PROCEDURE p() TO ROLE r1",
            "GRANT MONITOR ON TASK k TO ROLE r1");
        assertNeeds("MODIFY", "FUNCTION", "F", "D.S.F()", "COMMENT ON FUNCTION f() IS 'c'");
        assertNeeds("MODIFY", "PROCEDURE", "P", "D.S.P()", "COMMENT ON PROCEDURE p() IS 'c'");
        assertNeeds("OWNERSHIP", "TASK", "K", "D.S.K", "COMMENT ON TASK k IS 'c'");
        prepare("CREATE TAG g");
        assertNeeds("MODIFY", "TAG", "G", "D.S.G", "COMMENT ON TAG g IS 'c'");
        assertNeeds("MODIFY", "WAREHOUSE", "W", "W", "COMMENT ON WAREHOUSE w IS 'c'");
        assertNeeds("MODIFY", "DATABASE", "D", "D", "COMMENT ON DATABASE d IS 'c'");
        prepare("GRANT MODIFY ON WAREHOUSE w TO ROLE r1", "GRANT MODIFY ON DATABASE d TO ROLE r1");
        run("COMMENT ON WAREHOUSE w IS 'c'", "COMMENT ON DATABASE d IS 'c'");
    }

    @Test
    public void aPolicyAndASemanticViewAreTheirOwnersToDrop() {
        prepare("CREATE TABLE t (a INT)");
        for (final String[] kind : DROPPED) {
            prepare("CREATE " + kind[0] + " o " + kind[1]);
            assertRefused("OWNERSHIP", kind, null, "DROP " + kind[0] + " o");
            asSystem();
            run("DROP " + kind[0] + " o");
        }
    }

    @Test
    public void aSemanticViewIsItsOwnersToChange() {
        final String body = " TABLES (t PRIMARY KEY (a)) METRICS (t.m AS COUNT(a))";
        prepare("CREATE TABLE t (a INT)", "CREATE SEMANTIC VIEW v" + body,
            "GRANT CREATE SEMANTIC VIEW ON SCHEMA d.s TO ROLE r1", "GRANT SELECT ON TABLE t TO ROLE r1");
        for (final String sql : new String[] {"ALTER SEMANTIC VIEW v SET COMMENT = 'c'",
            "COMMENT ON SEMANTIC VIEW v IS 'c'", "ALTER SEMANTIC VIEW v RENAME TO v2"}) {
            assertHidden("Semantic View", "SEMANTIC VIEW", "D.S.V", sql);
        }
        assertTakenByHidden("Semantic_view", "V", "CREATE OR REPLACE SEMANTIC VIEW v" + body);
        run("CREATE SEMANTIC VIEW own" + body, "ALTER SEMANTIC VIEW own SET COMMENT = 'c'",
            "ALTER SEMANTIC VIEW own RENAME TO own2", "CREATE OR REPLACE SEMANTIC VIEW own2" + body,
            "DROP SEMANTIC VIEW own2");
    }
}
