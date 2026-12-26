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
 * A rename onto the name of an object the role holds no privilege on is refused as a CREATE of that name is, and a
 * statement over an object of a schema the role may not use tells of the schema alone. Engine only: the live account
 * allows no CREATE ROLE or GRANT.
 */
public class HiddenNameAndUnusedSchemaTest extends UnprivilegedRoleTestSupport {

    private static final String PROCEDURE = " RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'";
    private static final String EXTERNAL = "EXTERNAL FUNCTION hef() RETURNS VARIANT API_INTEGRATION = api AS "
        + "'https://a1.execute-api.us-east-1.amazonaws.com/p'";

    /** The kind of the refusal and the name it gives, the CREATE of the hidden and of the role's own, the rename. */
    private static final String[][] RENAMED = {
        {"Function", "H():NUMBER(38,0)", "CREATE FUNCTION h() RETURNS INT AS '1'",
            "CREATE FUNCTION o() RETURNS INT AS '1'", "ALTER FUNCTION o() RENAME TO h"},
        {"Procedure", "HP():NUMBER(38,0)", "CREATE PROCEDURE hp()" + PROCEDURE, "CREATE PROCEDURE op()" + PROCEDURE,
            "ALTER PROCEDURE op() RENAME TO hp"},
        {"File_format", "H", "CREATE FILE FORMAT h TYPE = CSV", "CREATE FILE FORMAT o TYPE = CSV",
            "ALTER FILE FORMAT o RENAME TO h"},
        {"Stage", "H", "CREATE STAGE h", "CREATE STAGE o", "ALTER STAGE o RENAME TO h"},
        {"Dynamic_table", "H",
            "CREATE DYNAMIC TABLE h TARGET_LAG = '1 day' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "CREATE DYNAMIC TABLE o TARGET_LAG = '1 day' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "ALTER DYNAMIC TABLE o RENAME TO h"},
        {"Password_policy", "HPW", "CREATE PASSWORD POLICY hpw", "CREATE PASSWORD POLICY opw",
            "ALTER PASSWORD POLICY opw RENAME TO hpw"},
        {"Masking_policy", "HM", "CREATE MASKING POLICY hm AS (v INT) RETURNS INT -> v",
            "CREATE MASKING POLICY om AS (v INT) RETURNS INT -> v", "ALTER MASKING POLICY om RENAME TO hm"},
    };

    private void prepareSchema() {
        prepare("CREATE TABLE t (a INT)", "GRANT ALL ON SCHEMA d.s TO ROLE r1", "GRANT SELECT ON TABLE t TO ROLE r1",
            "GRANT USAGE ON WAREHOUSE compute_wh TO ROLE r1");
    }

    @Test
    public void aRenameFindsAHiddenObjectsNameTaken() {
        prepareSchema();
        for (final String[] cell : RENAMED) {
            prepare(cell[2]);
            run(cell[3]);
            assertTakenByHidden(cell[0], cell[1], cell[4]);
            // The name is free once the hidden object is gone.
            final String own = cell[4].substring("ALTER ".length(), cell[4].indexOf(" RENAME"));
            prepare("DROP " + own.replaceFirst(" o", " h"));
            run(cell[4]);
        }
    }

    @Test
    public void aCreateFindsAHiddenRoutinesOrTablesNameTaken() {
        prepareSchema();
        prepare("CREATE PROCEDURE hp()" + PROCEDURE, "CREATE TABLE ht (a INT)",
            "CREATE STAGE ex URL = 's3://bucket/files/'", "GRANT USAGE ON STAGE ex TO ROLE r1",
            "CREATE API INTEGRATION api API_PROVIDER = aws_api_gateway API_AWS_ROLE_ARN = 'arn:aws:iam::1:role/r' "
                + "API_ALLOWED_PREFIXES = ('https://a1.execute-api.us-east-1.amazonaws.com/') ENABLED = TRUE",
            "GRANT USAGE ON INTEGRATION api TO ROLE r1", "CREATE " + EXTERNAL);
        final String table = "EXTERNAL TABLE ht LOCATION = @ex AUTO_REFRESH = FALSE FILE_FORMAT = (TYPE = CSV)";
        final String[][] cells = {
            {"Procedure", "HP():NUMBER(38,0)", "CREATE PROCEDURE hp()" + PROCEDURE},
            {"Function", "HEF():VARIANT", "CREATE " + EXTERNAL},
            {"Function", "HEF():VARIANT", "CREATE OR REPLACE " + EXTERNAL},
            {"External_table", "HT", "CREATE " + table},
            {"External_table", "HT", "CREATE OR REPLACE " + table},
        };
        for (final String[] cell : cells) {
            assertTakenByHidden(cell[0], cell[1], cell[2]);
        }
        // One the role knows answers for itself.
        prepare("GRANT USAGE ON PROCEDURE hp() TO ROLE r1", "GRANT USAGE ON FUNCTION hef() TO ROLE r1");
        assertEquals("SQL compilation error:\nObject 'HP' already exists.", refusal(cells[0][2]));
        assertEquals("SQL compilation error:\nObject 'HEF' already exists.", refusal(cells[1][2]));
        assertNeeds("OWNERSHIP", "FUNCTION", "HEF", "D.S.HEF()", cells[2][2]);
    }

    private void assertSchemaUnused(final String sql) {
        assertEquals("SQL compilation error:\nSchema 'D.FAR' does not exist or not authorized. Your primary role R1 "
            + "must have USAGE or any other privilege granted on SCHEMA D.FAR.", refusal(sql), sql);
    }

    @Test
    public void anObjectOfASchemaTheRoleMayNotUseIsNotTold() {
        prepare("CREATE SCHEMA d.far", "CREATE TABLE d.far.h (a INT)", "CREATE ROLE r2", "USE SCHEMA d.s",
            "CREATE TABLE d.s.mine (a INT)", "GRANT OWNERSHIP ON TABLE d.s.mine TO ROLE r1");
        final String[] statements = {"DROP TABLE d.far.h", "ALTER TABLE d.far.h RENAME TO d.far.h2",
            "CREATE TABLE d.far.h (a INT)", "CREATE OR REPLACE TABLE d.far.h (a INT)",
            "GRANT SELECT ON TABLE d.far.h TO ROLE r2", "ALTER TABLE mine RENAME TO d.far.h"};
        for (final String sql : statements) {
            assertSchemaUnused(sql);
        }
        prepare("GRANT USAGE ON SCHEMA d.far TO ROLE r1");
        assertHidden("Table", "TABLE", "D.FAR.H", statements[0]);
        assertHidden("Table", "TABLE", "D.FAR.H", statements[4]);
        assertTakenByHidden("Table", "D.FAR.H", statements[2]);
        assertTakenByHidden("Table", "D.FAR.H", statements[5]);
        prepare("GRANT OWNERSHIP ON TABLE d.far.h TO ROLE r1");
        run(statements[4], statements[0]);
    }

    /** A stream is read with SELECT on it and on its table, and with USAGE on the schema each lives in. */
    @Test
    public void aStreamsTableInASchemaTheRoleMayNotUse() {
        prepare("CREATE SCHEMA d.far", "CREATE TABLE d.far.src (a INT)",
            "CREATE STREAM d.s.st ON TABLE d.far.src", "INSERT INTO d.far.src VALUES (1)", "USE SCHEMA d.s",
            "GRANT SELECT ON STREAM st TO ROLE r1");
        final String sql = "SELECT a FROM st";
        assertSchemaUnused(sql);
        prepare("GRANT SELECT ON TABLE d.far.src TO ROLE r1");
        assertSchemaUnused(sql);
        prepare("GRANT USAGE ON SCHEMA d.far TO ROLE r1");
        assertEquals("1", scalar(sql));
        prepare("REVOKE SELECT ON TABLE d.far.src FROM ROLE r1");
        assertEquals("SQL access control error:\nInsufficient privileges to operate on source table 'SRC'. Your "
            + "primary role R1 must have SELECT granted on TABLE D.FAR.SRC.", refusal(sql));
    }
}
