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

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Statements that need a privilege on an object a role merely sees: each is refused by its full sentence, and runs
 * once the role is granted what the sentence names. The role holds every CREATE privilege on the schema, so that only
 * the privilege on the object is missing.
 */
public class StatementPrivilegeTest extends UnprivilegedRoleTestSupport {

    /**
     * Prepares an object as the engine's own user, asserts the statement refused for a privilege on it, and runs the
     * statement once the grant is made.
     *
     * @param setup     what makes the object, statements separated by a line of their own, or null for nothing
     * @param sql       the statement
     * @param privilege the privilege the refusal names
     * @param kind      the object's kind as the refusal names it first, "row_access_policy", then as it is granted on
     * @param name      the object's name in full
     * @param grant     the grant that lets the statement run, or null for one no role but its owner's can be given
     */
    private void needs(final String setup, final String sql, final String privilege, final String kind,
                       final String name, final String grant) {
        if (setup != null) {
            prepare(setup.split("\n"));
        }
        as("R1");
        final String granted = grantedKind(kind);
        final String simple = name.substring(name.lastIndexOf('.') + 1).replace("()", "");
        assertNeeds(privilege, kind, granted, simple, name, sql);
        runGranted(sql, grant);
    }

    /** As {@link #needs}, for an object the role holds no privilege on: the statement finds none. */
    private void hides(final String setup, final String sql, final String kind, final String name, final String grant) {
        if (setup != null) {
            prepare(setup.split("\n"));
        }
        as("R1");
        assertHidden(kind.substring(0, 1).toUpperCase(Locale.ROOT) + kind.substring(1).replace('_', ' '),
            grantedKind(kind), name, sql);
        runGranted(sql, grant);
    }

    private static String grantedKind(final String kind) {
        return kind.endsWith("_policy") ? "POLICY" : "view".equals(kind) ? "TABLE"
            : kind.toUpperCase(Locale.ROOT).replace('_', ' ');
    }

    private void runGranted(final String sql, final String grant) {
        if (grant == null) {
            asSystem();
        } else {
            prepare(grant);
        }
        run(sql);
    }

    private void owns(final String setup, final String sql, final String kind, final String name) {
        final String written = kind.replace('_', ' ') + " " + name;
        needs(setup, sql, "OWNERSHIP", kind, name,
            "GRANT OWNERSHIP ON " + written + " TO ROLE r1 COPY CURRENT GRANTS");
    }

    private void grantCreates(final String... kinds) {
        for (final String kind : kinds) {
            prepare("GRANT CREATE " + kind + " ON SCHEMA d.s TO ROLE r1");
        }
    }

    /** A table T the role does not own, and MINE and MYV, which it does. */
    private void prepareRelations() {
        prepare("CREATE TABLE t (a INT, b VARCHAR) CHANGE_TRACKING = TRUE", "INSERT INTO t VALUES (1, 'x')",
            "CREATE VIEW v CHANGE_TRACKING = TRUE AS SELECT a, b FROM t", "CREATE TABLE mine (a INT, b VARCHAR)",
            "GRANT OWNERSHIP ON TABLE mine TO ROLE r1");
    }

    @Test
    public void droppingAnObjectNeedsItsOwnership() {
        prepareRelations();
        owns("CREATE STREAM st ON TABLE t\nGRANT SELECT ON STREAM st TO ROLE r1", "DROP STREAM st",
            "stream", "D.S.ST");
        owns("CREATE STAGE sg\nCREATE PIPE p AS COPY INTO t FROM @sg\nALTER PIPE p SET PIPE_EXECUTION_PAUSED = TRUE\nGRANT MONITOR ON PIPE p TO ROLE r1",
            "DROP PIPE p", "pipe", "D.S.P");
        owns("CREATE PROCEDURE pr() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'\n"
            + "GRANT USAGE ON PROCEDURE pr() TO ROLE r1", "DROP PROCEDURE pr()", "procedure", "D.S.PR()");
        owns("CREATE SECRET sec TYPE = GENERIC_STRING SECRET_STRING = 'a'\nGRANT USAGE ON SECRET sec TO ROLE r1",
            "DROP SECRET sec", "secret", "D.S.SEC");
        owns("CREATE NETWORK RULE nr TYPE = IPV4 MODE = INGRESS VALUE_LIST = ('1.2.3.4')", "DROP NETWORK RULE nr",
            "network_rule", "D.S.NR");
        hides("CREATE PASSWORD POLICY pwp", "DROP PASSWORD POLICY pwp", "password_policy", "D.S.PWP",
            "GRANT OWNERSHIP ON PASSWORD POLICY pwp TO ROLE r1");
        hides("CREATE SESSION POLICY sp SESSION_IDLE_TIMEOUT_MINS = 30", "DROP SESSION POLICY sp", "session_policy",
            "D.S.SP", "GRANT OWNERSHIP ON SESSION POLICY sp TO ROLE r1");
        hides("CREATE AUTHENTICATION POLICY aup", "DROP AUTHENTICATION POLICY aup", "authentication_policy",
            "D.S.AUP", "GRANT OWNERSHIP ON AUTHENTICATION POLICY aup TO ROLE r1");
        owns("CREATE SESSION POLICY sp2 SESSION_IDLE_TIMEOUT_MINS = 30\nGRANT APPLY ON SESSION POLICY sp2 TO ROLE r1",
            "DROP SESSION POLICY sp2", "session_policy", "D.S.SP2");
        hides("CREATE PRIVACY POLICY pp AS () RETURNS PRIVACY_BUDGET -> NO_PRIVACY_POLICY()",
            "DROP PRIVACY POLICY pp", "privacy_policy", "D.S.PP", null);
        hides("CREATE STORAGE LIFECYCLE POLICY sl AS (x INT) RETURNS BOOLEAN -> x > 5",
            "DROP STORAGE LIFECYCLE POLICY sl", "storage_lifecycle_policy", "D.S.SL", null);
    }

    @Test
    public void replacingAnObjectNeedsItsOwnership() {
        prepareRelations();
        grantCreates("STREAM", "PIPE", "PROCEDURE", "FUNCTION", "SECRET", "MASKING POLICY", "ROW ACCESS POLICY");
        owns("CREATE STREAM st ON TABLE t\nGRANT SELECT ON STREAM st TO ROLE r1",
            "CREATE OR REPLACE STREAM st ON TABLE mine", "stream", "D.S.ST");
        owns("CREATE STAGE sg\nGRANT READ ON STAGE sg TO ROLE r1\nCREATE PIPE p AS COPY INTO t FROM @sg\n"
            + "ALTER PIPE p SET PIPE_EXECUTION_PAUSED = TRUE\nGRANT MONITOR ON PIPE p TO ROLE r1",
            "CREATE OR REPLACE PIPE p AS COPY INTO mine FROM @sg", "pipe", "D.S.P");
        owns("CREATE PROCEDURE pr() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'\n"
            + "GRANT USAGE ON PROCEDURE pr() TO ROLE r1",
            "CREATE OR REPLACE PROCEDURE pr() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 2; END'",
            "procedure", "D.S.PR()");
        owns("CREATE FUNCTION fn() RETURNS INT AS '1'\nGRANT USAGE ON FUNCTION fn() TO ROLE r1",
            "CREATE OR REPLACE FUNCTION fn() RETURNS INT AS '2'", "function", "D.S.FN()");
        final String external = "EXTERNAL FUNCTION ef() RETURNS VARIANT API_INTEGRATION = api AS "
            + "'https://a1.execute-api.us-east-1.amazonaws.com/p'";
        owns("CREATE API INTEGRATION api API_PROVIDER = aws_api_gateway API_AWS_ROLE_ARN = 'arn:aws:iam::1:role/r' "
            + "API_ALLOWED_PREFIXES = ('https://a1.execute-api.us-east-1.amazonaws.com/') ENABLED = TRUE\n"
            + "GRANT USAGE ON INTEGRATION api TO ROLE r1\nCREATE " + external + "\n"
            + "GRANT USAGE ON FUNCTION ef() TO ROLE r1", "CREATE OR REPLACE " + external, "function", "D.S.EF()");
        owns("CREATE SECRET sec TYPE = GENERIC_STRING SECRET_STRING = 'a'\nGRANT USAGE ON SECRET sec TO ROLE r1",
            "CREATE OR REPLACE SECRET sec TYPE = GENERIC_STRING SECRET_STRING = 'b'", "secret", "D.S.SEC");
        for (final String how : new String[] {"ALTER", "REPLACE"}) {
            owns("CREATE OR REPLACE MASKING POLICY mp" + how + " AS (x VARCHAR) RETURNS VARCHAR -> '***'\n"
                    + "GRANT APPLY ON MASKING POLICY mp" + how + " TO ROLE r1",
                "CREATE OR " + how + " MASKING POLICY mp" + how + " AS (x VARCHAR) RETURNS VARCHAR -> x",
                "masking_policy", "D.S.MP" + how);
            owns("CREATE OR REPLACE ROW ACCESS POLICY rp" + how + " AS (x INT) RETURNS BOOLEAN -> FALSE\n"
                    + "GRANT APPLY ON ROW ACCESS POLICY rp" + how + " TO ROLE r1",
                "CREATE OR " + how + " ROW ACCESS POLICY rp" + how + " AS (x INT) RETURNS BOOLEAN -> TRUE",
                "row_access_policy", "D.S.RP" + how);
        }
        owns("CREATE SCHEMA d.s2\nGRANT USAGE ON SCHEMA d.s2 TO ROLE r1\nUSE SCHEMA d.s",
            "CREATE OR ALTER SCHEMA d.s2 DATA_RETENTION_TIME_IN_DAYS = 0", "schema", "D.S2");
    }

    @Test
    public void creatingFromAnObjectNeedsAPrivilegeOnIt() {
        prepareRelations();
        grantCreates("TASK", "FILE FORMAT", "STREAM", "VIEW");
        prepare("GRANT INSERT ON TABLE mine TO ROLE r1");
        hides("CREATE STAGE sg",
            "COPY INTO mine FROM (SELECT $1, $2 FROM @sg)", "stage", "D.S.SG",
            "GRANT READ ON STAGE sg TO ROLE r1");
        owns("CREATE TASK tk SCHEDULE = '60 MINUTE' AS SELECT 1\nGRANT MONITOR ON TASK tk TO ROLE r1",
            "CREATE TASK tk2 CLONE tk", "task", "D.S.TK");
        hides("CREATE FILE FORMAT ff TYPE = CSV", "CREATE FILE FORMAT ff2 CLONE ff", "file_format",
            "D.S.FF", "GRANT USAGE ON FILE FORMAT ff TO ROLE r1");
        needs("GRANT REFERENCES ON VIEW v TO ROLE r1\nGRANT SELECT ON TABLE t TO ROLE r1", "CREATE STREAM stv ON VIEW v",
            "SELECT", "view", "D.S.V", "GRANT SELECT ON VIEW v TO ROLE r1");
        hides("CREATE MASKING POLICY mp AS (x VARCHAR) RETURNS VARCHAR -> '***'",
            "CREATE VIEW nv (a, b MASKING POLICY mp) AS SELECT 1, 'x'", "masking_policy", "D.S.MP",
            "GRANT APPLY ON MASKING POLICY mp TO ROLE r1");
    }

    @Test
    public void creatingAnObjectNeedsItsPrivilegeOnTheSchema() {
        prepare("CREATE TABLE src (a INT)", "CREATE STAGE exs URL = 's3://bucket/files/'", "GRANT USAGE ON STAGE exs TO ROLE r1", "CREATE WAREHOUSE w",
            "GRANT USAGE ON WAREHOUSE w TO ROLE r1", "CREATE SCHEMA d.s2", "USE SCHEMA d.s",
            "GRANT USAGE ON SCHEMA d.s2 TO ROLE r1");
        needs(null, "CREATE ALERT al WAREHOUSE = w SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1", "CREATE ALERT", "schema", "D.S",
            "GRANT CREATE ALERT ON SCHEMA d.s TO ROLE r1");
        needs(null, "CREATE EXTERNAL TABLE et LOCATION = @exs AUTO_REFRESH = FALSE FILE_FORMAT = (TYPE = CSV)", "CREATE EXTERNAL TABLE",
            "schema", "D.S", "GRANT CREATE EXTERNAL TABLE ON SCHEMA d.s TO ROLE r1");
        needs("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 day' WAREHOUSE = w AS SELECT a FROM src\n"
            + "GRANT OWNERSHIP ON DYNAMIC TABLE dt TO ROLE r1", "ALTER DYNAMIC TABLE dt RENAME TO d.s2.dt",
            "CREATE DYNAMIC TABLE", "schema", "D.S2", "GRANT CREATE DYNAMIC TABLE ON SCHEMA d.s2 TO ROLE r1");
    }

    @Test
    public void readingThePastNeedsSelect() {
        prepareRelations();
        prepare("GRANT REFERENCES ON TABLE t TO ROLE r1", "GRANT REFERENCES ON VIEW v TO ROLE r1");
        final String[] table = {"SELECT a, b FROM t AT(OFFSET => 0)", "SELECT a, b FROM IDENTIFIER('t') AT(OFFSET => 0)"};
        final String[] view = {"SELECT a, b FROM v AT(OFFSET => 0)", "SELECT a, b FROM IDENTIFIER('v') AT(OFFSET => 0)",
            "SELECT a, b FROM v CHANGES(INFORMATION => DEFAULT) AT(OFFSET => 0)",
            "SELECT a, b FROM IDENTIFIER('v') CHANGES(INFORMATION => DEFAULT) AT(OFFSET => 0)"};
        for (final String sql : table) {
            assertNeeds("SELECT", "TABLE", "T", "D.S.T", sql);
        }
        for (final String sql : view) {
            assertNeeds("SELECT", "VIEW", "TABLE", "V", "D.S.V", sql);
        }
        prepare("GRANT SELECT ON TABLE t TO ROLE r1", "GRANT SELECT ON VIEW v TO ROLE r1");
        for (final String sql : table) {
            assertEquals(1, query(sql).getRows().size(), sql);
        }
        for (final String sql : view) {
            run(sql);
        }
    }

    @Test
    public void attachingAPolicyAndTakingItOffNeedApply() {
        prepareRelations();
        prepare("CREATE JOIN POLICY jp AS () RETURNS JOIN_CONSTRAINT -> JOIN_CONSTRAINT(JOIN_REQUIRED => FALSE)",
            "CREATE AGGREGATION POLICY ap AS () RETURNS AGGREGATION_CONSTRAINT -> NO_AGGREGATION_CONSTRAINT()",
            "CREATE PROJECTION POLICY prp AS () RETURNS PROJECTION_CONSTRAINT -> PROJECTION_CONSTRAINT(ALLOW => TRUE)",
            "CREATE ROW ACCESS POLICY rp AS (x INT) RETURNS BOOLEAN -> TRUE",
            "CREATE VIEW myv AS SELECT 1 AS a, 'x' AS b", "GRANT OWNERSHIP ON VIEW myv TO ROLE r1");
        final String[][] kinds = {
            {"JOIN POLICY", "join_policy", "JP", "SET JOIN POLICY jp", "UNSET JOIN POLICY"},
            {"AGGREGATION POLICY", "aggregation_policy", "AP", "SET AGGREGATION POLICY ap",
                "UNSET AGGREGATION POLICY"},
            {"PROJECTION POLICY", "projection_policy", "PRP", "ALTER COLUMN a SET PROJECTION POLICY prp",
                "ALTER COLUMN a UNSET PROJECTION POLICY"},
            {"ROW ACCESS POLICY", "row_access_policy", "RP", "ADD ROW ACCESS POLICY rp ON (a)",
                "DROP ROW ACCESS POLICY rp"},
        };
        for (final String relation : new String[] {"VIEW myv", "TABLE mine"}) {
            for (final String[] kind : kinds) {
                final String grant = "GRANT APPLY ON " + kind[0] + " " + kind[2] + " TO ROLE r1";
                hides(null, "ALTER " + relation + " " + kind[3], kind[1], "D.S." + kind[2], grant);
                hides("REVOKE APPLY ON " + kind[0] + " " + kind[2] + " FROM ROLE r1",
                    "ALTER " + relation + " " + kind[4], kind[1], "D.S." + kind[2], grant);
                prepare("REVOKE APPLY ON " + kind[0] + " " + kind[2] + " FROM ROLE r1");
            }
        }
        prepare("GRANT APPLY ON ROW ACCESS POLICY rp TO ROLE r1");
        run("ALTER VIEW myv ADD ROW ACCESS POLICY rp ON (a)");
        hides("REVOKE APPLY ON ROW ACCESS POLICY rp FROM ROLE r1", "ALTER VIEW myv DROP ALL ROW ACCESS POLICIES",
            "row_access_policy", "D.S.RP", "GRANT APPLY ON ROW ACCESS POLICY rp TO ROLE r1");
    }

    @Test
    public void aTagsMaskingPolicyIsSetAndTakenOffWithApply() {
        prepare("CREATE MASKING POLICY mp AS (x VARCHAR) RETURNS VARCHAR -> '***'", "CREATE TAG tg",
            "GRANT OWNERSHIP ON TAG tg TO ROLE r1");
        final String grant = "GRANT APPLY ON MASKING POLICY mp TO ROLE r1";
        hides(null, "ALTER TAG tg SET MASKING POLICY mp", "masking_policy", "D.S.MP", grant);
        hides("REVOKE APPLY ON MASKING POLICY mp FROM ROLE r1", "ALTER TAG tg UNSET MASKING POLICY mp",
            "masking_policy", "D.S.MP", grant);
    }

    @Test
    public void aSwapNeedsOwnershipOfBothSides() {
        prepareRelations();
        prepare("GRANT SELECT ON TABLE t TO ROLE r1", "CREATE SCHEMA d.s2", "CREATE SCHEMA d.own",
            "GRANT OWNERSHIP ON SCHEMA d.own TO ROLE r1", "GRANT USAGE ON SCHEMA d.s2 TO ROLE r1",
            "CREATE DATABASE d2", "CREATE DATABASE own", "GRANT OWNERSHIP ON DATABASE own TO ROLE r1",
            "GRANT USAGE ON DATABASE d2 TO ROLE r1", "USE SCHEMA d.s");
        for (final String[] pair : new String[][] {
            {"TABLE", "mine", "t", "T", "D.S.T"}, {"SCHEMA", "d.own", "d.s2", "S2", "D.S2"},
            {"DATABASE", "own", "d2", "D2", "D2"},
        }) {
            final String there = "ALTER " + pair[0] + " " + pair[1] + " SWAP WITH " + pair[2];
            final String back = "ALTER " + pair[0] + " " + pair[2] + " SWAP WITH " + pair[1];
            assertNeeds("OWNERSHIP", pair[0], pair[3], pair[4], there);
            assertNeeds("OWNERSHIP", pair[0], pair[3], pair[4], back);
            prepare("GRANT OWNERSHIP ON " + pair[0] + " " + pair[2] + " TO ROLE r1 COPY CURRENT GRANTS");
            run(there);
        }
    }

    @Test
    public void renamingAndCommentingNeedOwnershipAndModify() {
        prepareRelations();
        prepare("CREATE WAREHOUSE w", "CREATE TABLE src (a INT)",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 day' WAREHOUSE = w AS SELECT a FROM src",
            "GRANT MONITOR ON DYNAMIC TABLE dt TO ROLE r1", "CREATE STAGE sg",
            "GRANT READ ON STAGE sg TO ROLE r1", "CREATE MATERIALIZED VIEW mv AS SELECT a FROM t",
            "GRANT SELECT ON TABLE mv TO ROLE r1", "GRANT REFERENCES ON VIEW v TO ROLE r1",
            "CREATE ALERT al WAREHOUSE = w SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1", "GRANT MONITOR ON ALERT al TO ROLE r1");
        grantCreates("DYNAMIC TABLE", "STAGE", "MATERIALIZED VIEW", "VIEW");
        assertNeeds("OWNERSHIP", "DYNAMIC_TABLE", "DT", "D.S.DT", "ALTER TABLE dt RENAME TO dt2");
        assertNeeds("MODIFY", "DYNAMIC_TABLE", "DT", "D.S.DT", "ALTER TABLE dt SET COMMENT = 'c'");
        assertNeeds("OWNERSHIP", "STAGE", "SG", "D.S.SG", "ALTER STAGE sg RENAME TO sg2");
        assertNeeds("OWNERSHIP", "MATERIALIZED_VIEW", "TABLE", "MV", "D.S.MV",
            "ALTER MATERIALIZED VIEW mv RENAME TO mv2");
        assertNeeds("OWNERSHIP", "VIEW", "TABLE", "V", "D.S.V", "ALTER DYNAMIC TABLE v RENAME TO v2");
        assertNeeds("MODIFY", "ALERT", "AL", "D.S.AL", "COMMENT ON ALERT al IS 'c'");
        assertNeeds("MODIFY", "ALERT", "AL", "D.S.AL", "ALTER ALERT al SET COMMENT = 'c'");
        prepare("GRANT OWNERSHIP ON DYNAMIC TABLE dt TO ROLE r1 COPY CURRENT GRANTS",
            "GRANT OWNERSHIP ON STAGE sg TO ROLE r1 COPY CURRENT GRANTS",
            "GRANT OWNERSHIP ON VIEW mv TO ROLE r1 COPY CURRENT GRANTS",
            "GRANT OWNERSHIP ON VIEW v TO ROLE r1 COPY CURRENT GRANTS",
            "GRANT OWNERSHIP ON ALERT al TO ROLE r1 COPY CURRENT GRANTS");
        run("ALTER TABLE dt SET COMMENT = 'c'", "ALTER TABLE dt RENAME TO dt2", "ALTER STAGE sg RENAME TO sg2",
            "ALTER MATERIALIZED VIEW mv RENAME TO mv2", "ALTER DYNAMIC TABLE v RENAME TO v2",
            "COMMENT ON ALERT al IS 'c'", "ALTER ALERT al SET COMMENT = 'c'");
    }
}
