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

import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Attaching a join or an aggregation policy asks APPLY on the policy, on a table and on a view alike. What ALTER TABLE
 * changes of a view, and what ALTER MATERIALIZED VIEW changes, asks MODIFY on it. A policy's and a network rule's
 * comment is set by a role that may alter it. A role with no privilege on the object is told that it is not there;
 * one that holds another is told which privilege it lacks.
 */
public class AttachAndCommentPrivilegeTest extends UnprivilegedRoleTestSupport {

    private static final String JOIN_POLICY =
        "CREATE JOIN POLICY jp AS () RETURNS JOIN_CONSTRAINT -> JOIN_CONSTRAINT(JOIN_REQUIRED => FALSE)";
    private static final String AGGREGATION_POLICY =
        "CREATE AGGREGATION POLICY ap AS () RETURNS AGGREGATION_CONSTRAINT -> NO_AGGREGATION_CONSTRAINT()";
    private static final String PROJECTION_POLICY =
        "CREATE PROJECTION POLICY pp AS () RETURNS PROJECTION_CONSTRAINT -> PROJECTION_CONSTRAINT(ALLOW => TRUE)";

    /** The policies of a schema whose comment their owner sets: the kind, its CREATE's words and its noun. */
    private static final String[][] COMMENTED = {
        {"JOIN POLICY", "AS () RETURNS JOIN_CONSTRAINT -> JOIN_CONSTRAINT(JOIN_REQUIRED => FALSE)", "Join policy"},
        {"AGGREGATION POLICY", "AS () RETURNS AGGREGATION_CONSTRAINT -> NO_AGGREGATION_CONSTRAINT()",
            "Aggregation policy"},
        {"PROJECTION POLICY", "AS () RETURNS PROJECTION_CONSTRAINT -> PROJECTION_CONSTRAINT(ALLOW => TRUE)",
            "Projection policy"},
        {"PRIVACY POLICY", "AS () RETURNS PRIVACY_BUDGET -> NO_PRIVACY_POLICY()", "Privacy policy"},
        {"PASSWORD POLICY", "", "Password policy"},
        {"SESSION POLICY", "", "Session policy"},
        {"AUTHENTICATION POLICY", "", "Authentication policy"},
    };

    @Test
    public void aJoinOrAnAggregationPolicyIsAttachedWithApplyOnIt() {
        prepare("CREATE TABLE t (a INT)", "CREATE TABLE own (a INT)", "CREATE VIEW ownv AS SELECT a FROM t",
            JOIN_POLICY, AGGREGATION_POLICY, "GRANT OWNERSHIP ON TABLE own TO ROLE r1",
            "GRANT OWNERSHIP ON VIEW ownv TO ROLE r1");
        for (final String target : new String[] {"ALTER TABLE own", "ALTER VIEW ownv", "ALTER TABLE ownv"}) {
            assertHidden("Join policy", "POLICY", "D.S.JP", target + " SET JOIN POLICY jp");
            assertHidden("Aggregation policy", "POLICY", "D.S.AP", target + " SET AGGREGATION POLICY ap");
        }
        prepare("GRANT APPLY ON JOIN POLICY jp TO ROLE r1", "GRANT APPLY ON AGGREGATION POLICY ap TO ROLE r1");
        run("ALTER TABLE own SET JOIN POLICY jp", "ALTER TABLE own SET AGGREGATION POLICY ap",
            "ALTER VIEW ownv SET JOIN POLICY jp", "ALTER VIEW ownv SET AGGREGATION POLICY ap",
            "ALTER TABLE ownv UNSET JOIN POLICY", "ALTER TABLE ownv UNSET AGGREGATION POLICY",
            "ALTER TABLE ownv SET JOIN POLICY jp", "ALTER TABLE ownv SET AGGREGATION POLICY ap");
        asSystem();
        assertEquals("2", scalar("SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.POLICY_REFERENCES(REF_ENTITY_NAME => "
            + "'d.s.own', REF_ENTITY_DOMAIN => 'TABLE'))"));
        assertEquals("2", scalar("SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.POLICY_REFERENCES(REF_ENTITY_NAME => "
            + "'d.s.ownv', REF_ENTITY_DOMAIN => 'VIEW'))"));
    }

    @Test
    public void alterTableChangesAViewsOwnSettingsWithModifyOnTheView() {
        prepare("CREATE TABLE t (a INT)", "CREATE VIEW v AS SELECT a FROM t", "CREATE TAG tg", PROJECTION_POLICY,
            "GRANT APPLY ON TAG tg TO ROLE r1", "GRANT APPLY ON PROJECTION POLICY pp TO ROLE r1");
        final String[] changes = {"ALTER TABLE v SET TAG tg = 'x'",
            "ALTER TABLE v MODIFY COLUMN a SET PROJECTION POLICY pp",
            "ALTER TABLE v MODIFY COLUMN a UNSET PROJECTION POLICY"};
        for (final String sql : changes) {
            assertHidden("View", "TABLE", "D.S.V", sql);
        }
        prepare("GRANT REFERENCES ON VIEW v TO ROLE r1");
        for (final String sql : changes) {
            assertNeeds("MODIFY", "VIEW", "TABLE", "V", "D.S.V", sql);
        }
        prepare("GRANT MODIFY ON VIEW v TO ROLE r1");
        run(changes);
        asSystem();
        assertEquals("x", scalar("SELECT SYSTEM$GET_TAG('tg', 'd.s.v', 'TABLE')"));
    }

    @Test
    public void aMaterializedViewIsAlteredWithModifyOnIt() {
        prepare("CREATE TABLE t (a INT)", "CREATE MATERIALIZED VIEW mv AS SELECT a FROM t");
        final String[] changes = {"ALTER MATERIALIZED VIEW mv SET SECURE",
            "ALTER MATERIALIZED VIEW mv SET COMMENT = 'c'"};
        for (final String sql : changes) {
            assertHidden("Materialized view", "TABLE", "D.S.MV", sql);
        }
        prepare("GRANT REFERENCES ON MATERIALIZED VIEW mv TO ROLE r1");
        for (final String sql : changes) {
            assertNeeds("MODIFY", "MATERIALIZED_VIEW", "TABLE", "MV", "D.S.MV", sql);
        }
        prepare("GRANT MODIFY ON MATERIALIZED VIEW mv TO ROLE r1");
        run(changes);
        asSystem();
        assertEquals("c", shown("SHOW MATERIALIZED VIEWS LIKE 'MV'", "comment"));
    }

    @Test
    public void aPolicysCommentIsSetByItsOwner() {
        for (final String[] kind : COMMENTED) {
            prepare("CREATE " + kind[0] + " o " + kind[1]);
            final String sql = "COMMENT ON " + kind[0] + " o IS 'c'";
            assertHidden(kind[2], "POLICY", "D.S.O", sql);
            if (kind[1].isEmpty()) {
                // An account's policy is applied by a role that does not own it, which may not alter it.
                prepare("GRANT APPLY ON " + kind[0] + " o TO ROLE r1");
                assertNeeds("OWNERSHIP", kind[0].replace(' ', '_'), "POLICY", "O", "D.S.O", sql);
            }
            if ("PRIVACY POLICY".equals(kind[0])) {
                // No privilege on a privacy policy is granted here, so its owner is the one that created it.
                asSystem();
            } else {
                prepare("GRANT OWNERSHIP ON " + kind[0] + " o TO ROLE r1 REVOKE CURRENT GRANTS");
            }
            run(sql);
            assertEquals("c", shown("SHOW " + plural(kind[0]) + " LIKE 'O'", "comment"), kind[0]);
            run("DROP " + kind[0] + " o");
        }
    }

    /** A column of the one row a SHOW answers. */
    private String shown(final String sql, final String column) {
        final ResultSet rows = query(sql);
        assertEquals(1, rows.getRows().size(), sql);
        for (int i = 0; i < rows.getColumns().size(); i++) {
            if (rows.getColumns().get(i).getName().equalsIgnoreCase(column)) {
                return String.valueOf(rows.getRows().get(0).getValue(i));
            }
        }
        throw new AssertionError(sql + " has no column " + column);
    }

    private static String plural(final String kind) {
        return kind.substring(0, kind.length() - 1).toUpperCase(Locale.ROOT) + "IES";
    }

    @Test
    public void aNetworkRulesCommentIsSetByItsOwner() {
        prepare("CREATE NETWORK RULE nr TYPE = IPV4 VALUE_LIST = ('192.0.2.1') MODE = INGRESS");
        final String sql = "COMMENT ON NETWORK RULE nr IS 'c'";
        assertNeeds("OWNERSHIP", "NETWORK_RULE", "NETWORK RULE", "NR", "D.S.NR", sql);
        assertEquals(refusal("ALTER NETWORK RULE nr SET COMMENT = 'c'"), refusal(sql));
        prepare("GRANT OWNERSHIP ON NETWORK RULE nr TO ROLE r1");
        run(sql);
        assertEquals("c", shown("SHOW NETWORK RULES LIKE 'NR'", "comment"));
    }
}
