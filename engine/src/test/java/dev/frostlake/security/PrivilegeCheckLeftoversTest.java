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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Privilege checks on paths that reach an object sideways: a CREATE OR REPLACE … CLONE over another role's object, a
 * read or a write through a SYSTEM$REFERENCE token, ALTER TABLE naming a materialized view, a tag or a projection
 * policy set on another role's view, and a time travel read written through IDENTIFIER(). Each is refused to a role
 * that lacks the privilege - an object the role holds nothing on reads as one that is not there - and allowed to one
 * that holds it. Engine only: the live account allows no CREATE ROLE or GRANT.
 */
public class PrivilegeCheckLeftoversTest {

    private static final String HIDDEN = " does not exist or not authorized. Your primary role PC_NONE must have at "
        + "least one privilege granted on TABLE ";
    private static final String DONE = "Statement executed successfully.";

    private DatabaseEngine engine;
    private String systemRole;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        systemRole = engine.getSessionContext().getCurrentRole();
        for (final String sql : new String[] {
            "CREATE DATABASE pc", "USE SCHEMA pc.public",
            "CREATE ROLE pc_owner", "CREATE ROLE pc_none", "CREATE ROLE pc_some", "CREATE ROLE pc_ok",
            "CREATE USER pc_u DEFAULT_SECONDARY_ROLES = ()",
            "GRANT ROLE pc_owner TO USER pc_u", "GRANT ROLE pc_none TO USER pc_u", "GRANT ROLE pc_some TO USER pc_u",
            "GRANT ROLE pc_ok TO USER pc_u",
            "CREATE TABLE t (a INT, b INT) CHANGE_TRACKING = TRUE", "INSERT INTO t VALUES (1, 2)",
            "CREATE TABLE src (a INT, b INT)",
            "CREATE MATERIALIZED VIEW mv AS SELECT a FROM t",
            "CREATE VIEW v AS SELECT a, b FROM t",
            "CREATE STREAM st ON TABLE t",
            "CREATE TAG tg",
            "CREATE PROJECTION POLICY pp AS () RETURNS PROJECTION_CONSTRAINT -> PROJECTION_CONSTRAINT(ALLOW => TRUE)",
        }) {
            engine.execute(sql);
        }
        for (final String role : new String[] {"pc_owner", "pc_none", "pc_some", "pc_ok"}) {
            engine.execute("GRANT USAGE ON DATABASE pc TO ROLE " + role);
            engine.execute("GRANT USAGE, CREATE TABLE, CREATE STREAM ON SCHEMA pc.public TO ROLE " + role);
            engine.execute("GRANT SELECT ON TABLE src TO ROLE " + role);
        }
        for (final String sql : new String[] {
            "GRANT OWNERSHIP ON MATERIALIZED VIEW mv TO ROLE pc_owner",
            "GRANT OWNERSHIP ON VIEW v TO ROLE pc_owner", "GRANT OWNERSHIP ON STREAM st TO ROLE pc_owner",
            "GRANT OWNERSHIP ON TABLE t TO ROLE pc_owner",
            "GRANT APPLY ON TAG tg TO ROLE pc_owner", "GRANT APPLY ON PROJECTION POLICY pp TO ROLE pc_owner",
            "GRANT APPLY ON TAG tg TO ROLE pc_some", "GRANT APPLY ON PROJECTION POLICY pp TO ROLE pc_some",
            "GRANT APPLY ON TAG tg TO ROLE pc_none", "GRANT APPLY ON PROJECTION POLICY pp TO ROLE pc_none",
            "GRANT INSERT ON TABLE t TO ROLE pc_some", "GRANT REFERENCES ON MATERIALIZED VIEW mv TO ROLE pc_some",
            "GRANT REFERENCES ON VIEW v TO ROLE pc_some",
            "GRANT SELECT ON TABLE t TO ROLE pc_ok", "GRANT SELECT ON MATERIALIZED VIEW mv TO ROLE pc_ok",
            "GRANT SELECT ON VIEW v TO ROLE pc_ok", "GRANT SELECT ON STREAM st TO ROLE pc_ok",
        }) {
            engine.execute(sql);
        }
    }

    @AfterEach
    public void tearDown() {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser("SYSTEM");
        engine.setCurrentRole(systemRole);
        engine.shutdown();
    }

    private void as(final String role) {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser("pc_u");
        engine.setCurrentRole(role);
        engine.execute("USE SCHEMA pc.public");
    }

    private String say(final String sql) {
        try {
            final StringBuilder out = new StringBuilder();
            for (final Row row : engine.executeQuery(sql).getRows()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < row.getValues().size(); i++) {
                    out.append(i == 0 ? "" : "|").append(row.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    private static String lacks(final String role, final String privilege, final String kind, final String name,
                                final String on) {
        return "REFUSED SQL access control error:\nInsufficient privileges to operate on " + kind + " '" + name
            + "'. Your primary role " + role + " must have " + privilege + " granted on " + on + ".";
    }

    @Test
    public void replacingAnotherRolesObjectByACloneTakesItsOwnership() {
        as("pc_none");
        assertEquals("REFUSED SQL compilation error:\nTable 'T' already exists, but current role has no privileges on "
            + "it. If this is unexpected and you cannot resolve this problem, contact your system administrator. "
            + "ACCOUNTADMIN role may be required to manage the privileges on the object.",
            say("CREATE OR REPLACE TABLE t CLONE src"));
        as("pc_ok");
        assertEquals(lacks("PC_OK", "OWNERSHIP", "table", "T", "TABLE PC.PUBLIC.T"),
            say("CREATE OR REPLACE TABLE t CLONE src"));
        assertEquals(lacks("PC_OK", "OWNERSHIP", "stream", "ST", "STREAM PC.PUBLIC.ST"),
            say("CREATE OR REPLACE STREAM st CLONE st"));
        assertEquals("1|2", say("SELECT * FROM t"));
        as("pc_owner");
        assertEquals("Stream ST successfully created.", say("CREATE OR REPLACE STREAM st CLONE st"));
        assertEquals("Table T successfully created.", say("CREATE OR REPLACE TABLE t CLONE src"));
        assertEquals("", say("SELECT * FROM t"));
    }

    @Test
    public void aReferenceTokenGivesNoPrivilegeTheRoleLacks() {
        // A relation the role holds nothing on is not known to it: no token is issued, as for one that is not there.
        as("pc_none");
        assertEquals("REFUSED SQL compilation error:\nTable 'NOSUCH'" + HIDDEN + "NOSUCH.",
            say("SELECT SYSTEM$REFERENCE('TABLE', 'nosuch', 'SESSION', 'SELECT')"));
        assertEquals("REFUSED SQL compilation error:\nTable 'T'" + HIDDEN + "T.",
            say("SELECT SYSTEM$REFERENCE('TABLE', 't', 'SESSION', 'SELECT')"));
        assertEquals("REFUSED SQL compilation error:\nTable 'PC.PUBLIC.T'" + HIDDEN + "PC.PUBLIC.T.",
            say("SELECT SYSTEM$REFERENCE('TABLE', 'pc.public.t', 'SESSION', 'SELECT')"));
        assertEquals("REFUSED SQL compilation error:\nView 'V'" + HIDDEN + "V.",
            say("SELECT SYSTEM$REFERENCE('VIEW', 'v', 'SESSION', 'SELECT')"));
        assertEquals("REFUSED SQL compilation error:\nStream 'ST' does not exist or not authorized. Your primary role "
            + "PC_NONE must have at least one privilege granted on STREAM ST.",
            say("SELECT SYSTEM$REFERENCE('STREAM', 'st', 'SESSION', 'SELECT')"));
        // Its kind is not told either: a hidden view asked for as a table is a table that is not there.
        assertEquals("REFUSED SQL compilation error:\nTable 'V'" + HIDDEN + "V.",
            say("SELECT SYSTEM$REFERENCE('TABLE', 'v', 'SESSION', 'SELECT')"));
        assertEquals("REFUSED SQL compilation error:\nTable 'MV'" + HIDDEN + "MV.",
            say("SELECT SYSTEM$REFERENCE('TABLE', 'mv', 'SESSION', 'SELECT')"));
        as("pc_ok");
        assertEquals("REFUSED Object type VIEW does not match the specified type TABLE for reference creation",
            say("SELECT SYSTEM$REFERENCE('TABLE', 'v', 'SESSION', 'SELECT')"));
        as("pc_some");
        say("SET r = (SELECT SYSTEM$REFERENCE('TABLE', 't', 'SESSION', 'SELECT'))");
        assertEquals(lacks("PC_SOME", "SELECT", "table", "T", "TABLE PC.PUBLIC.T"),
            say("SELECT * FROM IDENTIFIER($r)"));
        say("SET w = (SELECT SYSTEM$REFERENCE('TABLE', 't', 'SESSION', 'INSERT'))");
        assertEquals("1", say("INSERT INTO IDENTIFIER($w) VALUES (5, 6)"));
        as("pc_ok");
        say("SET r = (SELECT SYSTEM$REFERENCE('TABLE', 't', 'SESSION', 'SELECT'))");
        assertEquals("1|2 ;; 5|6", say("SELECT * FROM IDENTIFIER($r) ORDER BY 1"));
        say("SET w = (SELECT SYSTEM$REFERENCE('TABLE', 't', 'SESSION', 'INSERT'))");
        assertEquals(lacks("PC_OK", "INSERT", "table", "T", "TABLE PC.PUBLIC.T"),
            say("INSERT INTO IDENTIFIER($w) VALUES (7, 8)"));
        say("SET v = (SELECT SYSTEM$REFERENCE('VIEW', 'v', 'SESSION', 'SELECT'))");
        assertEquals("1|2 ;; 5|6", say("SELECT * FROM IDENTIFIER($v) ORDER BY 1"));
        as("pc_some");
        say("SET v = (SELECT SYSTEM$REFERENCE('VIEW', 'v', 'SESSION', 'SELECT'))");
        assertEquals(lacks("PC_SOME", "SELECT", "view", "V", "TABLE PC.PUBLIC.V"),
            say("SELECT * FROM IDENTIFIER($v)"));
    }

    @Test
    public void alterTableOverAMaterializedViewTakesThePrivilegeOnTheView() {
        as("pc_none");
        assertEquals("REFUSED SQL compilation error:\nMaterialized view 'PC.PUBLIC.MV'" + HIDDEN + "PC.PUBLIC.MV.",
            say("ALTER TABLE mv CLUSTER BY (a)"));
        as("pc_ok");
        assertEquals(lacks("PC_OK", "MODIFY", "materialized_view", "MV", "TABLE PC.PUBLIC.MV"),
            say("ALTER TABLE mv CLUSTER BY (a)"));
        assertEquals(lacks("PC_OK", "OWNERSHIP", "materialized_view", "MV", "TABLE PC.PUBLIC.MV"),
            say("ALTER TABLE mv RENAME TO mv2"));
        as("pc_owner");
        assertEquals(DONE, say("ALTER TABLE mv CLUSTER BY (a)"));
    }

    @Test
    public void aTagOrAProjectionPolicyOnAnotherRolesViewIsRefused() {
        as("pc_none");
        for (final String sql : new String[] {"ALTER VIEW v SET TAG tg = 'x'",
            "ALTER VIEW v MODIFY COLUMN a SET TAG tg = 'x'", "ALTER VIEW v MODIFY COLUMN a SET PROJECTION POLICY pp"}) {
            assertEquals("REFUSED SQL compilation error:\nView 'PC.PUBLIC.V'" + HIDDEN + "PC.PUBLIC.V.", say(sql), sql);
        }
        // APPLY on the tag and on the policy is not enough: the view is another role's.
        as("pc_some");
        for (final String sql : new String[] {"ALTER VIEW v SET TAG tg = 'x'",
            "ALTER VIEW v MODIFY COLUMN a SET TAG tg = 'x'", "ALTER VIEW v MODIFY COLUMN a SET PROJECTION POLICY pp"}) {
            assertEquals(lacks("PC_SOME", "MODIFY", "view", "V", "TABLE PC.PUBLIC.V"), say(sql), sql);
        }
        as("pc_owner");
        assertEquals(DONE, say("ALTER VIEW v SET TAG tg = 'x'"));
        assertEquals(DONE, say("ALTER VIEW v MODIFY COLUMN a SET TAG tg = 'y'"));
        assertEquals(DONE, say("ALTER VIEW v MODIFY COLUMN a SET PROJECTION POLICY pp"));
        assertEquals("x", say("SELECT SYSTEM$GET_TAG('tg', 'v', 'TABLE')"));
    }

    @Test
    public void timeTravelThroughIdentifierTakesThePrivilegeOnWhatItNames() {
        final String noTravel = "REFUSED SQL compilation error:\nFailure during expansion of view 'MV': SQL "
            + "compilation error: Time travel is not supported for materialized views.";
        as("pc_none");
        assertEquals("REFUSED SQL compilation error:\nObject 'MV'" + HIDDEN + "MV.",
            say("SELECT * FROM IDENTIFIER('mv') AT (OFFSET => 0)"));
        assertEquals("REFUSED SQL compilation error:\nObject 'PC.PUBLIC.MV'" + HIDDEN + "PC.PUBLIC.MV.",
            say("SELECT * FROM IDENTIFIER('pc.public.mv') AT (OFFSET => 0)"));
        assertEquals("REFUSED SQL compilation error:\nObject 'ST'" + HIDDEN + "ST.",
            say("SELECT * FROM IDENTIFIER('st') AT (OFFSET => 0)"));
        assertEquals("REFUSED SQL compilation error:\nObject 'T'" + HIDDEN + "T.",
            say("SELECT * FROM IDENTIFIER('t') AT (OFFSET => 0)"));
        as("pc_some");
        assertEquals(lacks("PC_SOME", "SELECT", "materialized_view", "MV", "TABLE PC.PUBLIC.MV"),
            say("SELECT * FROM IDENTIFIER('mv') AT (OFFSET => 0)"));
        assertEquals(lacks("PC_SOME", "SELECT", "table", "T", "TABLE PC.PUBLIC.T"),
            say("SELECT * FROM IDENTIFIER('t') AT (OFFSET => 0)"));
        // A role that may read them is past the privilege, and meets what the kind itself answers.
        as("pc_ok");
        assertEquals(noTravel, say("SELECT * FROM IDENTIFIER('mv') AT (OFFSET => 0)"));
        assertEquals("REFUSED SQL compilation error: Cannot select from stream ST: Selecting from streams with time "
            + "travel is not supported in line 1 position 25", say("SELECT * FROM IDENTIFIER('st') AT (OFFSET => 0)"));
        assertEquals("1|2", say("SELECT * FROM IDENTIFIER('t') AT (OFFSET => 0)"));
    }

    /** MODIFY is no privilege of a user: IMPERSONATE, MODIFY PROGRAMMATIC AUTHENTICATION METHODS, MONITOR (documented). */
    @Test
    public void modifyIsNoPrivilegeOfAUser() {
        assertEquals("REFUSED SQL compilation error:\nInvalid object type 'USER' for privilege 'MODIFY'.",
            say("GRANT MODIFY ON USER pc_u TO ROLE pc_ok"));
        assertEquals(DONE, say("GRANT MONITOR ON USER pc_u TO ROLE pc_ok"));
    }
}
