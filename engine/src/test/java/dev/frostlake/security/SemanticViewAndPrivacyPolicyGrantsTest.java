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
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Privileges on a semantic view and on a privacy policy are granted, revoked and listed as the documentation gives
 * them: SELECT, REFERENCES and MONITOR on a semantic view, APPLY on a privacy policy, OWNERSHIP on either. A role
 * that holds nothing on one is told it is not there, one that holds a privilege sees it and is told what it lacks,
 * and its owner changes it. Engine only: the live account allows no CREATE ROLE or GRANT.
 */
public class SemanticViewAndPrivacyPolicyGrantsTest extends UnprivilegedRoleTestSupport {

    private static final String SEMANTIC_VIEW = "SEMANTIC VIEW sv TABLES (x PRIMARY KEY (a)) DIMENSIONS (x.a AS a)";
    private static final String PRIVACY_POLICY =
        "CREATE PRIVACY POLICY pp AS () RETURNS PRIVACY_BUDGET -> NO_PRIVACY_POLICY()";

    /** The privilege and the grantee of each grant a SHOW GRANTS lists, in name order: "SELECT>R1 ;; …". */
    private String grants(final String sql) {
        final ResultSet listed = query(sql);
        int privilege = -1;
        int grantee = -1;
        for (int i = 0; i < listed.getColumns().size(); i++) {
            final String column = listed.getColumns().get(i).getName();
            if ("privilege".equalsIgnoreCase(column)) {
                privilege = i;
            } else if ("grantee_name".equalsIgnoreCase(column)) {
                grantee = i;
            }
        }
        final List<String> cells = new ArrayList<>();
        for (final Row row : listed.getRows()) {
            cells.add(row.getValue(privilege) + ">" + row.getValue(grantee));
        }
        Collections.sort(cells);
        return String.join(" ;; ", cells);
    }

    @Test
    public void aSemanticViewTakesSelectReferencesAndMonitor() {
        prepare("CREATE TABLE x (a INT)", "CREATE " + SEMANTIC_VIEW);
        asSystem();
        final String owner = scalar("SELECT CURRENT_ROLE()");
        run("GRANT SELECT ON SEMANTIC VIEW sv TO ROLE r1");
        assertEquals("OWNERSHIP>" + owner + " ;; SELECT>R1", grants("SHOW GRANTS ON SEMANTIC VIEW sv"));
        run("GRANT REFERENCES, MONITOR ON SEMANTIC VIEW d.s.sv TO ROLE r1");
        assertEquals("MONITOR>R1 ;; OWNERSHIP>" + owner + " ;; REFERENCES>R1 ;; SELECT>R1",
            grants("SHOW GRANTS ON SEMANTIC VIEW sv"));
        run("REVOKE REFERENCES ON SEMANTIC VIEW sv FROM ROLE r1");
        assertEquals("MONITOR>R1 ;; OWNERSHIP>" + owner + " ;; SELECT>R1", grants("SHOW GRANTS ON SEMANTIC VIEW sv"));
        run("REVOKE ALL ON SEMANTIC VIEW sv FROM ROLE r1");
        assertEquals("OWNERSHIP>" + owner, grants("SHOW GRANTS ON SEMANTIC VIEW sv"));
        // ALL is the three privileges the kind takes.
        run("GRANT ALL ON SEMANTIC VIEW sv TO ROLE r1");
        assertEquals("MONITOR>R1 ;; OWNERSHIP>" + owner + " ;; REFERENCES>R1 ;; SELECT>R1",
            grants("SHOW GRANTS ON SEMANTIC VIEW sv"));
    }

    @Test
    public void aSemanticViewRefusesAnotherKindsPrivilegeAndAnotherKindsObject() {
        prepare("CREATE TABLE x (a INT)", "CREATE VIEW v AS SELECT a FROM x", "CREATE " + SEMANTIC_VIEW);
        asSystem();
        final String role = scalar("SELECT CURRENT_ROLE()");
        for (final String privilege : new String[] {"INSERT", "USAGE", "APPLY", "UPDATE"}) {
            assertEquals("SQL compilation error:\nInvalid object type 'SEMANTIC_VIEW' for privilege '" + privilege + "'.",
                refusal("GRANT " + privilege + " ON SEMANTIC VIEW sv TO ROLE r1"), privilege);
        }
        for (final String name : new String[] {"X", "V", "NOSUCH"}) {
            assertEquals("SQL compilation error:\nSemantic View 'D.S." + name + "' does not exist or not authorized. "
                + "Your primary role " + role + " must have at least one privilege granted on SEMANTIC VIEW D.S." + name
                + ".", refusal("GRANT SELECT ON SEMANTIC VIEW " + name + " TO ROLE r1"), name);
        }
        assertEquals("SQL compilation error:\nSemantic View 'D.S.X' does not exist or not authorized. Your primary role "
            + role + " must have at least one privilege granted on SEMANTIC VIEW D.S.X.",
            refusal("SHOW GRANTS ON SEMANTIC VIEW x"));
        assertEquals("OWNERSHIP>" + role, grants("SHOW GRANTS ON SEMANTIC VIEW sv"));
    }

    @Test
    public void aSemanticViewIsHiddenThenSeenThenOwned() {
        prepare("CREATE TABLE x (a INT)", "CREATE " + SEMANTIC_VIEW, "GRANT SELECT ON TABLE x TO ROLE r1",
            "GRANT CREATE SEMANTIC VIEW ON SCHEMA d.s TO ROLE r1");
        final String[] changes = {"ALTER SEMANTIC VIEW sv SET COMMENT = 'c'", "COMMENT ON SEMANTIC VIEW sv IS 'c'",
            "ALTER SEMANTIC VIEW sv RENAME TO sv2", "DROP SEMANTIC VIEW sv"};
        // Nothing held: the view is not there.
        for (final String sql : changes) {
            assertHidden("Semantic View", "SEMANTIC VIEW", "D.S.SV", sql);
        }
        assertHidden("Semantic View", "SEMANTIC VIEW", "D.S.SV", "DESCRIBE SEMANTIC VIEW sv");
        assertHidden("Semantic View", "SEMANTIC VIEW", "D.S.SV", "SHOW GRANTS ON SEMANTIC VIEW sv");
        assertHidden("Semantic View", "SEMANTIC VIEW", "D.S.SV", "GRANT SELECT ON SEMANTIC VIEW sv TO ROLE PUBLIC");
        assertEquals(0, query("SHOW SEMANTIC VIEWS").getRows().size());
        // A privilege held: the view is seen, and changing it takes its ownership.
        prepare("GRANT SELECT ON SEMANTIC VIEW sv TO ROLE r1");
        assertEquals(1, query("SHOW SEMANTIC VIEWS").getRows().size());
        assertEquals(8, query("DESCRIBE SEMANTIC VIEW sv").getRows().size());
        for (final String sql : changes) {
            assertNeeds("OWNERSHIP", "SEMANTIC_VIEW", "SEMANTIC VIEW", "SV", "D.S.SV", sql);
        }
        assertNeeds("OWNERSHIP", "SEMANTIC_VIEW", "SEMANTIC VIEW", "SV", "D.S.SV", "CREATE OR REPLACE " + SEMANTIC_VIEW);
        // Its owner changes it.
        prepare("GRANT OWNERSHIP ON SEMANTIC VIEW sv TO ROLE r1 REVOKE CURRENT GRANTS");
        assertEquals("OWNERSHIP>R1", grants("SHOW GRANTS ON SEMANTIC VIEW sv"));
        run("ALTER SEMANTIC VIEW sv SET COMMENT = 'c'", "CREATE OR REPLACE " + SEMANTIC_VIEW,
            "GRANT SELECT ON SEMANTIC VIEW sv TO ROLE PUBLIC", "ALTER SEMANTIC VIEW sv RENAME TO sv2");
        assertEquals("OWNERSHIP>R1 ;; SELECT>PUBLIC", grants("SHOW GRANTS ON SEMANTIC VIEW sv2"));
        run("DROP SEMANTIC VIEW sv2");
        assertEquals(0, query("SHOW SEMANTIC VIEWS").getRows().size());
        // A view that takes the name later starts with its owner's grant alone.
        run("CREATE SEMANTIC VIEW sv2 TABLES (x PRIMARY KEY (a)) DIMENSIONS (x.a AS a)");
        assertEquals("OWNERSHIP>R1", grants("SHOW GRANTS ON SEMANTIC VIEW sv2"));
    }

    @Test
    public void aPrivacyPolicyTakesApplyAndOwnership() {
        prepare(PRIVACY_POLICY);
        asSystem();
        final String owner = scalar("SELECT CURRENT_ROLE()");
        for (final String privilege : new String[] {"SELECT", "USAGE", "MODIFY"}) {
            assertEquals("SQL compilation error:\nInvalid object type 'POLICY' for privilege '" + privilege + "'.",
                refusal("GRANT " + privilege + " ON PRIVACY POLICY pp TO ROLE r1"), privilege);
        }
        assertEquals("SQL compilation error:\nPrivacy policy 'D.S.NOSUCH' does not exist or not authorized. Your primary "
            + "role " + owner + " must have at least one privilege granted on POLICY D.S.NOSUCH.",
            refusal("GRANT APPLY ON PRIVACY POLICY nosuch TO ROLE r1"));
        run("GRANT APPLY ON PRIVACY POLICY pp TO ROLE r1");
        assertEquals("APPLY>R1 ;; OWNERSHIP>" + owner, grants("SHOW GRANTS ON PRIVACY POLICY pp"));
        run("REVOKE APPLY ON PRIVACY POLICY pp FROM ROLE r1");
        assertEquals("OWNERSHIP>" + owner, grants("SHOW GRANTS ON PRIVACY POLICY pp"));
        run("GRANT ALL ON PRIVACY POLICY pp TO ROLE r1");
        assertEquals("APPLY>R1 ;; OWNERSHIP>" + owner, grants("SHOW GRANTS ON PRIVACY POLICY pp"));
    }

    @Test
    public void aPrivacyPolicyIsHiddenThenSeenThenOwned() {
        prepare(PRIVACY_POLICY);
        final String[] changes = {"ALTER PRIVACY POLICY pp SET COMMENT = 'c'", "DROP PRIVACY POLICY pp"};
        for (final String sql : changes) {
            assertHidden("Privacy policy", "POLICY", "D.S.PP", sql);
        }
        assertHidden("Privacy policy", "POLICY", "D.S.PP", "COMMENT ON PRIVACY POLICY pp IS 'c'");
        assertHidden("Privacy policy", "POLICY", "D.S.PP", "DESCRIBE PRIVACY POLICY pp");
        assertEquals(0, query("SHOW PRIVACY POLICIES").getRows().size());
        prepare("GRANT APPLY ON PRIVACY POLICY pp TO ROLE r1");
        assertEquals(1, query("SHOW PRIVACY POLICIES").getRows().size());
        assertEquals(1, query("DESCRIBE PRIVACY POLICY pp").getRows().size());
        for (final String sql : changes) {
            assertNeeds("OWNERSHIP", "PRIVACY_POLICY", "POLICY", "PP", "D.S.PP", sql);
        }
        prepare("GRANT OWNERSHIP ON PRIVACY POLICY pp TO ROLE r1 REVOKE CURRENT GRANTS");
        assertEquals("OWNERSHIP>R1", grants("SHOW GRANTS ON PRIVACY POLICY pp"));
        run("ALTER PRIVACY POLICY pp SET COMMENT = 'c'", "GRANT APPLY ON PRIVACY POLICY pp TO ROLE PUBLIC",
            "DROP PRIVACY POLICY pp");
        assertEquals(0, query("SHOW PRIVACY POLICIES").getRows().size());
    }

    @Test
    public void aPrivacyPolicyIsSetOnATableWithApplyOnIt() {
        prepare(PRIVACY_POLICY, "CREATE TABLE own (a INT)", "CREATE VIEW ownv AS SELECT a FROM own",
            "GRANT OWNERSHIP ON VIEW ownv TO ROLE r1", "GRANT OWNERSHIP ON TABLE own TO ROLE r1");
        assertHidden("Privacy policy", "POLICY", "D.S.PP", "ALTER TABLE own ADD PRIVACY POLICY pp ENTITY KEY (a)");
        prepare("GRANT APPLY ON PRIVACY POLICY pp TO ROLE r1");
        run("ALTER TABLE own ADD PRIVACY POLICY pp ENTITY KEY (a)");
        asSystem();
        assertEquals("PP", scalar("SELECT policy_name FROM TABLE(INFORMATION_SCHEMA.POLICY_REFERENCES("
            + "REF_ENTITY_NAME => 'd.s.own', REF_ENTITY_DOMAIN => 'TABLE'))"));
        // Dropping it from the table asks the same.
        prepare("REVOKE APPLY ON PRIVACY POLICY pp FROM ROLE r1");
        assertHidden("Privacy policy", "POLICY", "D.S.PP", "ALTER TABLE own DROP PRIVACY POLICY pp");
        prepare("GRANT APPLY ON PRIVACY POLICY pp TO ROLE r1");
        run("ALTER TABLE own DROP PRIVACY POLICY pp", "ALTER TABLE own ADD PRIVACY POLICY pp ENTITY KEY (a)");
        // A view and a new table ask it too.
        prepare("REVOKE APPLY ON PRIVACY POLICY pp FROM ROLE r1", "GRANT CREATE TABLE ON SCHEMA d.s TO ROLE r1");
        assertHidden("Privacy policy", "POLICY", "D.S.PP", "ALTER VIEW ownv ADD PRIVACY POLICY pp ENTITY KEY (a)");
        assertHidden("Privacy policy", "POLICY", "D.S.PP",
            "CREATE TABLE own2 (a INT) WITH PRIVACY POLICY pp ENTITY KEY (a)");
        prepare("GRANT APPLY ON PRIVACY POLICY pp TO ROLE r1");
        run("ALTER VIEW ownv ADD PRIVACY POLICY pp ENTITY KEY (a)",
            "CREATE TABLE own2 (a INT) WITH PRIVACY POLICY pp ENTITY KEY (a)");
        // The account's APPLY PRIVACY POLICY is no privilege a GRANT takes.
        asSystem();
        assertEquals("SQL compilation error:\nInvalid object type 'ACCOUNT' for privilege 'APPLY PRIVACY POLICY'.",
            refusal("GRANT APPLY PRIVACY POLICY ON ACCOUNT TO ROLE r1"));
    }
}
