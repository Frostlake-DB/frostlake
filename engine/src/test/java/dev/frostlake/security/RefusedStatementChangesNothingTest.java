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

import dev.frostlake.storage.Row;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A statement refused for a privilege leaves the object as it was: its definition, its rows, its name and what is set
 * on it. The role knows the object by another privilege and lacks the one the statement asks alone; given that one,
 * the same statement goes through and shows in the same place. Engine only: the live account allows no CREATE ROLE or
 * GRANT.
 */
public class RefusedStatementChangesNothingTest extends UnprivilegedRoleTestSupport {

    private static final String PROCEDURE = " PROCEDURE o() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN ";
    private static final String CONSTRAINT = " AS () RETURNS PROJECTION_CONSTRAINT -> PROJECTION_CONSTRAINT(ALLOW => ";

    /**
     * What a role may do to an object O that it knows and does not own: the kind, the CREATE, the privilege by which
     * the role knows it, the statement, and the query that shows what the statement changes.
     */
    private static final String[][] OWNED = {
        {"STREAM", "CREATE STREAM o ON TABLE t", "SELECT", "DROP STREAM o", "SHOW STREAMS"},
        {"STREAM", "CREATE STREAM o ON TABLE t", "SELECT", "CREATE OR REPLACE STREAM o ON TABLE mine", "SHOW STREAMS"},
        {"PIPE", "CREATE PIPE o AS COPY INTO t FROM @sg", "MONITOR", "DROP PIPE o", "SHOW PIPES"},
        {"PIPE", "CREATE PIPE o AS COPY INTO t FROM @sg", "MONITOR",
            "CREATE OR REPLACE PIPE o AS COPY INTO mine FROM @sg", "SELECT GET_DDL('PIPE', 'o')"},
        {"PROCEDURE", "CREATE" + PROCEDURE + "1; END'", "USAGE", "DROP PROCEDURE o()", "SHOW USER PROCEDURES"},
        {"PROCEDURE", "CREATE" + PROCEDURE + "1; END'", "USAGE", "CREATE OR REPLACE" + PROCEDURE + "2; END'",
            "CALL o()"},
        {"FUNCTION", "CREATE FUNCTION o() RETURNS INT AS '1'", "USAGE",
            "CREATE OR REPLACE FUNCTION o() RETURNS INT AS '2'", "SELECT o()"},
        {"SECRET", "CREATE SECRET o TYPE = GENERIC_STRING SECRET_STRING = 'a' COMMENT = 'old'", "USAGE",
            "DROP SECRET o", "SHOW SECRETS"},
        {"SECRET", "CREATE SECRET o TYPE = GENERIC_STRING SECRET_STRING = 'a' COMMENT = 'old'", "USAGE",
            "CREATE OR REPLACE SECRET o TYPE = GENERIC_STRING SECRET_STRING = 'b' COMMENT = 'new'", "SHOW SECRETS"},
        {"PASSWORD POLICY", "CREATE PASSWORD POLICY o PASSWORD_MIN_LENGTH = 12", "APPLY", "DROP PASSWORD POLICY o",
            "SHOW PASSWORD POLICIES"},
        {"PASSWORD POLICY", "CREATE PASSWORD POLICY o PASSWORD_MIN_LENGTH = 12", "APPLY",
            "CREATE OR REPLACE PASSWORD POLICY o PASSWORD_MIN_LENGTH = 9", "DESCRIBE PASSWORD POLICY o"},
        {"MASKING POLICY", "CREATE MASKING POLICY o AS (v INT) RETURNS INT -> 0", "APPLY",
            "CREATE OR ALTER MASKING POLICY o AS (v INT) RETURNS INT -> v", "DESCRIBE MASKING POLICY o"},
        {"MASKING POLICY", "CREATE MASKING POLICY o AS (v INT) RETURNS INT -> 0", "APPLY",
            "CREATE OR REPLACE MASKING POLICY o AS (v INT) RETURNS INT -> v", "DESCRIBE MASKING POLICY o"},
        {"MASKING POLICY", "CREATE MASKING POLICY o AS (v INT) RETURNS INT -> 0", "APPLY",
            "COMMENT ON MASKING POLICY o IS 'c'", "SHOW MASKING POLICIES"},
        {"ROW ACCESS POLICY", "CREATE ROW ACCESS POLICY o AS (v INT) RETURNS BOOLEAN -> FALSE", "APPLY",
            "CREATE OR ALTER ROW ACCESS POLICY o AS (v INT) RETURNS BOOLEAN -> TRUE", "DESCRIBE ROW ACCESS POLICY o"},
        {"ROW ACCESS POLICY", "CREATE ROW ACCESS POLICY o AS (v INT) RETURNS BOOLEAN -> FALSE", "APPLY",
            "CREATE OR REPLACE ROW ACCESS POLICY o AS (v INT) RETURNS BOOLEAN -> TRUE",
            "DESCRIBE ROW ACCESS POLICY o"},
        {"PROJECTION POLICY", "CREATE PROJECTION POLICY o" + CONSTRAINT + "FALSE)", "APPLY",
            "DROP PROJECTION POLICY o", "SHOW PROJECTION POLICIES"},
        {"PRIVACY POLICY", "CREATE PRIVACY POLICY o AS () RETURNS PRIVACY_BUDGET -> NO_PRIVACY_POLICY()", "APPLY",
            "DROP PRIVACY POLICY o", "SHOW PRIVACY POLICIES"},
        {"TASK", "CREATE TASK o SCHEDULE = '60 MINUTE' AS SELECT 1", "MONITOR", "CREATE OR REPLACE TASK o CLONE k",
            "SELECT GET_DDL('TASK', 'o')"},
        {"FILE FORMAT", "CREATE FILE FORMAT o TYPE = JSON", "USAGE", "CREATE OR REPLACE FILE FORMAT o CLONE ff",
            "SHOW FILE FORMATS LIKE 'O'"},
        {"STAGE", "CREATE STAGE o URL = 's3://bucket/one/'", "USAGE", "CREATE OR REPLACE STAGE o CLONE ex",
            "SHOW STAGES LIKE 'O'"},
        {"STAGE", "CREATE STAGE o", "READ", "ALTER STAGE o RENAME TO o2", "SHOW STAGES"},
        {"TABLE", "CREATE TABLE o AS SELECT 7 AS a", "SELECT", "ALTER TABLE mine SWAP WITH o", "SELECT a FROM o"},
        {"TABLE", "CREATE TABLE o AS SELECT 7 AS a", "SELECT", "ALTER TABLE o SWAP WITH mine", "SELECT a FROM o"},
        {"VIEW", "CREATE VIEW o AS SELECT 1 AS a", "SELECT", "COMMENT ON VIEW o IS 'c'", "SHOW VIEWS LIKE 'O'"},
        {"MATERIALIZED VIEW", "CREATE MATERIALIZED VIEW o AS SELECT a FROM t", "SELECT",
            "ALTER MATERIALIZED VIEW o RENAME TO o2", "SHOW MATERIALIZED VIEWS"},
        {"MATERIALIZED VIEW", "CREATE MATERIALIZED VIEW o AS SELECT a FROM t", "SELECT",
            "ALTER VIEW o RENAME TO o2", "SHOW MATERIALIZED VIEWS"},
        {"DYNAMIC TABLE", "CREATE DYNAMIC TABLE o TARGET_LAG = '1 day' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "SELECT", "ALTER TABLE o RENAME TO o2", "SHOW DYNAMIC TABLES"},
    };

    /** What a role may set with MODIFY on an object O that it knows by another privilege, as {@link #OWNED} has it. */
    private static final String[][] MODIFIED = {
        {"VIEW", "CREATE VIEW o AS SELECT 1 AS a", "SELECT", "ALTER VIEW o SET SECURE", "SHOW VIEWS LIKE 'O'"},
        {"DYNAMIC TABLE", "CREATE DYNAMIC TABLE o TARGET_LAG = '1 day' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "SELECT", "ALTER TABLE o SET COMMENT = 'c'", "SHOW DYNAMIC TABLES"},
        {"ALERT", "CREATE ALERT o WAREHOUSE = compute_wh SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1",
            "MONITOR", "ALTER ALERT o SET COMMENT = 'c'", "SHOW ALERTS"},
        {"ALERT", "CREATE ALERT o WAREHOUSE = compute_wh SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1",
            "MONITOR", "COMMENT ON ALERT o IS 'c'", "SHOW ALERTS"},
    };

    /** Everything a query answers, as one text. */
    private String state(final String sql) {
        asSystem();
        final StringBuilder all = new StringBuilder();
        for (final Row row : query(sql).getRows()) {
            all.append(row.getValues()).append('\n');
        }
        return all.toString();
    }

    /** The engine's own user reads what R1 comes to own. */
    @BeforeEach
    public void inheritWhatTheRoleOwns() {
        asSystem();
        run("GRANT ROLE r1 TO ROLE SYSADMIN");
    }

    private void prepareSchema() {
        prepare("CREATE TABLE t (a INT)", "CREATE STAGE sg", "CREATE TABLE mine AS SELECT 8 AS a",
            "CREATE FILE FORMAT ff TYPE = CSV", "CREATE STAGE ex URL = 's3://bucket/two/'",
            "CREATE TASK k SCHEDULE = '61 MINUTE' AS SELECT 2", "GRANT OWNERSHIP ON TABLE mine TO ROLE r1",
            "GRANT OWNERSHIP ON TASK k TO ROLE r1", "GRANT READ ON STAGE sg TO ROLE r1",
            "GRANT USAGE ON STAGE ex TO ROLE r1", "GRANT USAGE ON FILE FORMAT ff TO ROLE r1",
            "GRANT ALL ON SCHEMA d.s TO ROLE r1");
    }

    /** Refused, nothing changed; granted, changed. */
    private void refusedThenRun(final String privilege, final String[] cell) {
        final String kind = cell[0];
        final boolean routine = "PROCEDURE".equals(kind) || "FUNCTION".equals(kind);
        final String object = kind + (routine ? " o()" : " o");
        prepare(cell[1]);
        if ("PIPE".equals(kind)) {
            // A running pipe is handed to no other role.
            prepare("ALTER PIPE o SET PIPE_EXECUTION_PAUSED = TRUE");
        }
        prepare("GRANT " + cell[2] + " ON " + object + " TO ROLE r1");
        final String before = state(cell[4]);
        as("R1");
        final String granted = kind.endsWith("POLICY") ? "POLICY"
            : kind.endsWith("VIEW") || "DYNAMIC TABLE".equals(kind) ? "TABLE" : kind;
        assertNeeds(privilege, "DYNAMIC TABLE".equals(kind) ? kind : kind.replace(' ', '_'), granted, "O",
            routine ? "D.S.O()" : "D.S.O", cell[3]);
        assertEquals(before, state(cell[4]), cell[3]);
        prepare("GRANT " + privilege + " ON " + object + " TO ROLE r1"
            + ("OWNERSHIP".equals(privilege) ? " COPY CURRENT GRANTS" : ""));
        final String held = state(cell[4]);
        as("R1");
        run(cell[3]);
        assertNotEquals(held, state(cell[4]), cell[3]);
        // The next statement starts from a schema of its own.
        prepare("DROP SCHEMA d.s", "CREATE SCHEMA d.s", "GRANT USAGE ON SCHEMA d.s TO ROLE r1", "USE SCHEMA d.s");
    }

    @Test
    public void whatItsOwnerAloneMayDo() {
        for (final String[] cell : OWNED) {
            prepareSchema();
            refusedThenRun("OWNERSHIP", cell);
        }
    }

    @Test
    public void whatModifyLetsARoleDo() {
        for (final String[] cell : MODIFIED) {
            prepareSchema();
            refusedThenRun("MODIFY", cell);
        }
    }

    /** A policy stays where it is while a role that owns the relation or the tag lacks APPLY on it. */
    @Test
    public void aPolicyIsTakenOffWithApplyAlone() {
        prepare("CREATE TABLE own (a INT, b VARCHAR, c INT)",
            "CREATE VIEW ownv AS SELECT 1 AS a, 'x' AS b, 2 AS c", "CREATE TAG tg",
            "CREATE ROW ACCESS POLICY rp AS (v INT) RETURNS BOOLEAN -> TRUE",
            "CREATE JOIN POLICY jp AS () RETURNS JOIN_CONSTRAINT -> JOIN_CONSTRAINT(JOIN_REQUIRED => FALSE)",
            "CREATE AGGREGATION POLICY ap AS () RETURNS AGGREGATION_CONSTRAINT -> NO_AGGREGATION_CONSTRAINT()",
            "CREATE PROJECTION POLICY pp" + CONSTRAINT + "TRUE)",
            "CREATE MASKING POLICY mp AS (v VARCHAR) RETURNS VARCHAR -> '***'");
        asSystem();
        for (final String relation : new String[] {"TABLE own", "VIEW ownv"}) {
            run("ALTER " + relation + " ADD ROW ACCESS POLICY rp ON (a)", "ALTER " + relation + " SET JOIN POLICY jp",
                "ALTER " + relation + " SET AGGREGATION POLICY ap",
                "ALTER " + relation + " MODIFY COLUMN c SET PROJECTION POLICY pp",
                "ALTER " + relation + " MODIFY COLUMN b SET MASKING POLICY mp");
        }
        run("ALTER TAG tg SET MASKING POLICY mp", "GRANT OWNERSHIP ON TABLE own TO ROLE r1",
            "GRANT OWNERSHIP ON VIEW ownv TO ROLE r1", "GRANT OWNERSHIP ON TAG tg TO ROLE r1");
        final String[][] taken = {
            {"ROW ACCESS POLICY", "Row access policy", "rp", "DROP ROW ACCESS POLICY rp"},
            {"JOIN POLICY", "Join policy", "jp", "UNSET JOIN POLICY"},
            {"AGGREGATION POLICY", "Aggregation policy", "ap", "UNSET AGGREGATION POLICY"},
            {"PROJECTION POLICY", "Projection policy", "pp", "MODIFY COLUMN c UNSET PROJECTION POLICY"},
        };
        for (final String[] policy : taken) {
            final String name = "D.S." + policy[2].toUpperCase(Locale.ROOT);
            final String uses = "SELECT ref_entity_name, ref_column_name, policy_status FROM TABLE("
                + "d.INFORMATION_SCHEMA.POLICY_REFERENCES(POLICY_NAME => 'd.s." + policy[2] + "')) ORDER BY 1, 2";
            final String before = state(uses);
            as("R1");
            for (final String relation : new String[] {"TABLE own", "VIEW ownv"}) {
                assertHidden(policy[1], "POLICY", name, "ALTER " + relation + " " + policy[3]);
            }
            assertEquals(before, state(uses), policy[0]);
            prepare("GRANT APPLY ON " + policy[0] + " " + policy[2] + " TO ROLE r1");
            run("ALTER TABLE own " + policy[3], "ALTER VIEW ownv " + policy[3]);
            assertEquals("", state(uses), policy[0]);
        }
        final String uses = "SELECT ref_entity_name, ref_entity_domain FROM TABLE("
            + "d.INFORMATION_SCHEMA.POLICY_REFERENCES(POLICY_NAME => 'd.s.mp')) WHERE ref_entity_domain = 'TAG'";
        assertEquals("[TG, TAG]\n", state(uses));
        as("R1");
        assertHidden("Masking policy", "POLICY", "D.S.MP", "ALTER TAG tg UNSET MASKING POLICY mp");
        assertEquals("[TG, TAG]\n", state(uses));
        prepare("GRANT APPLY ON MASKING POLICY mp TO ROLE r1");
        run("ALTER TAG tg UNSET MASKING POLICY mp");
        assertEquals("", state(uses));
    }

    @Test
    public void aRefusedSwapOfASchemaOrADatabaseLeavesBoth() {
        prepare("CREATE SCHEMA d.own", "CREATE TABLE d.own.t AS SELECT 1 AS a", "CREATE SCHEMA d.other",
            "CREATE TABLE d.other.t AS SELECT 2 AS a", "CREATE DATABASE own",
            "CREATE TABLE own.public.t AS SELECT 1 AS a",
            "CREATE DATABASE other", "CREATE TABLE other.public.t AS SELECT 2 AS a",
            "GRANT OWNERSHIP ON SCHEMA d.own TO ROLE r1", "GRANT OWNERSHIP ON DATABASE own TO ROLE r1",
            "GRANT USAGE ON SCHEMA d.other TO ROLE r1", "GRANT USAGE ON DATABASE other TO ROLE r1");
        final String[][] pairs = {{"SCHEMA", "d.own", "d.other", "D.OTHER", "d.own.t"},
            {"DATABASE", "own", "other", "OTHER", "own.public.t"}};
        for (final String[] pair : pairs) {
            for (final String sql : new String[] {"ALTER " + pair[0] + " " + pair[1] + " SWAP WITH " + pair[2],
                "ALTER " + pair[0] + " " + pair[2] + " SWAP WITH " + pair[1]}) {
                as("R1");
                assertNeeds("OWNERSHIP", pair[0], "OTHER", pair[3], sql);
                assertEquals("[1]\n", state("SELECT a FROM " + pair[4]), sql);
            }
            prepare("GRANT OWNERSHIP ON " + pair[0] + " " + pair[2] + " TO ROLE r1 COPY CURRENT GRANTS");
            run("ALTER " + pair[0] + " " + pair[1] + " SWAP WITH " + pair[2]);
            assertEquals("[2]\n", state("SELECT a FROM " + pair[4]), pair[0]);
        }
    }

    /** The kind, what follows CREATE and the name, and the same for the replacement. */
    private static final String[][] REPLACED = {
        {"TABLE", "(a INT) COMMENT = 'old'", "(a INT) COMMENT = 'new'"},
        {"VIEW", "COMMENT = 'old' AS SELECT a FROM t", "COMMENT = 'new' AS SELECT a FROM t"},
        {"MATERIALIZED VIEW", "COMMENT = 'old' AS SELECT a FROM t", "COMMENT = 'new' AS SELECT a FROM t"},
        {"DYNAMIC TABLE", "TARGET_LAG = '1 day' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "TARGET_LAG = '2 days' WAREHOUSE = compute_wh AS SELECT a FROM t"},
        {"STREAM", "ON TABLE t COMMENT = 'old'", "ON TABLE t COMMENT = 'new'"},
        {"PIPE", "COMMENT = 'old' AS COPY INTO t FROM @sg", "COMMENT = 'new' AS COPY INTO t FROM @sg"},
        {"TASK", "SCHEDULE = '60 MINUTE' AS SELECT 1", "SCHEDULE = '61 MINUTE' AS SELECT 1"},
        {"ALERT", "WAREHOUSE = compute_wh SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1",
            "WAREHOUSE = compute_wh SCHEDULE = '61 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1"},
        {"SEQUENCE", "COMMENT = 'old'", "COMMENT = 'new'"},
        {"STAGE", "COMMENT = 'old'", "COMMENT = 'new'"},
        {"FILE FORMAT", "TYPE = CSV COMMENT = 'old'", "TYPE = CSV COMMENT = 'new'"},
        {"TAG", "COMMENT = 'old'", "COMMENT = 'new'"},
        {"MASKING POLICY", "AS (v INT) RETURNS INT -> v COMMENT = 'old'",
            "AS (v INT) RETURNS INT -> v COMMENT = 'new'"},
        {"ROW ACCESS POLICY", "AS (v INT) RETURNS BOOLEAN -> TRUE COMMENT = 'old'",
            "AS (v INT) RETURNS BOOLEAN -> TRUE COMMENT = 'new'"},
        {"PASSWORD POLICY", "COMMENT = 'old'", "COMMENT = 'new'"},
        {"SESSION POLICY", "COMMENT = 'old'", "COMMENT = 'new'"},
        {"SECRET", "TYPE = GENERIC_STRING SECRET_STRING = 'a' COMMENT = 'old'",
            "TYPE = GENERIC_STRING SECRET_STRING = 'a' COMMENT = 'new'"},
        {"CONTACT", "URL = 'https://example.com' COMMENT = 'old'", "URL = 'https://example.com' COMMENT = 'new'"},
        {"SEMANTIC VIEW", "TABLES (t PRIMARY KEY (a)) METRICS (t.m AS COUNT(a)) COMMENT = 'old'",
            "TABLES (t PRIMARY KEY (a)) METRICS (t.m AS COUNT(a)) COMMENT = 'new'"},
        {"FUNCTION", "RETURNS INT COMMENT = 'old' AS '1'", "RETURNS INT COMMENT = 'new' AS '1'"},
        {"PROCEDURE", "RETURNS INT LANGUAGE SQL COMMENT = 'old' AS 'BEGIN RETURN 1; END'",
            "RETURNS INT LANGUAGE SQL COMMENT = 'new' AS 'BEGIN RETURN 1; END'"},
    };

    /** The owner of an object may not replace it in a schema it may create none in, and keeps the one it has. */
    @Test
    public void aReplacementTheSchemaDoesNotAllowLeavesTheOldObject() {
        for (final String[] cell : REPLACED) {
            final boolean routine = "PROCEDURE".equals(cell[0]) || "FUNCTION".equals(cell[0]);
            final String object = cell[0] + (routine ? " o()" : " o");
            final String shown = "SHOW " + (routine ? "USER " : "") + (cell[0].endsWith("POLICY")
                ? cell[0].substring(0, cell[0].length() - 1) + "IES" : cell[0] + "S") + " LIKE 'O'";
            prepare("CREATE TABLE t (a INT)", "CREATE STAGE sg", "GRANT SELECT, INSERT ON TABLE t TO ROLE r1",
                "GRANT READ ON STAGE sg TO ROLE r1", "GRANT USAGE ON WAREHOUSE compute_wh TO ROLE r1",
                "CREATE " + object + " " + cell[1]);
            if ("PIPE".equals(cell[0])) {
                prepare("ALTER PIPE o SET PIPE_EXECUTION_PAUSED = TRUE");
            }
            prepare("GRANT OWNERSHIP ON " + object + " TO ROLE r1");
            final String before = state(shown);
            as("R1");
            final String sql = "CREATE OR REPLACE " + object + " " + cell[2];
            assertNeeds("CREATE " + cell[0], "SCHEMA", "S", "D.S", sql);
            assertEquals(before, state(shown), sql);
            prepare("GRANT CREATE " + cell[0] + " ON SCHEMA d.s TO ROLE r1");
            run(sql);
            assertNotEquals(before, state(shown), sql);
            prepare("DROP SCHEMA d.s", "CREATE SCHEMA d.s", "GRANT USAGE ON SCHEMA d.s TO ROLE r1", "USE SCHEMA d.s");
        }
    }
}
