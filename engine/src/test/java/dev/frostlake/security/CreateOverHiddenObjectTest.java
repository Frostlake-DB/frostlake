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
 * A CREATE, or a rename, over the name of an object the role holds no privilege on is refused for it, whatever the
 * statement says of an object it finds: the refusal names the kind the statement creates, a routine with what it
 * returns (live-verified). A tag is never hidden, and an object the role knows is refused as before.
 */
public class CreateOverHiddenObjectTest extends UnprivilegedRoleTestSupport {

    /** The kind the refusal opens with, the name it gives and the statement. */
    private static final String[][] TAKEN = {
        {"Table", "H", "CREATE TABLE h (a INT)"},
        {"Table", "H", "CREATE OR REPLACE TABLE h (a INT)"},
        {"Table", "H", "CREATE TABLE IF NOT EXISTS h (a INT)"},
        {"Table", "H", "CREATE TABLE h AS SELECT 1 a"},
        {"Table", "H", "CREATE TABLE h LIKE own"},
        {"Table", "H", "CREATE TABLE h CLONE own"},
        {"Table", "HV", "CREATE TABLE hv (a INT)"},
        {"Table", "H", "ALTER TABLE own RENAME TO h"},
        {"View", "HV", "CREATE VIEW hv AS SELECT 2 a"},
        {"View", "HV", "CREATE OR REPLACE VIEW hv AS SELECT 2 a"},
        {"View", "HV", "CREATE VIEW IF NOT EXISTS hv AS SELECT 2 a"},
        {"View", "H", "CREATE VIEW h AS SELECT 1 a"},
        {"Sequence", "HS", "CREATE SEQUENCE hs"},
        {"Sequence", "HS", "CREATE OR REPLACE SEQUENCE hs"},
        {"Sequence", "HS", "CREATE SEQUENCE IF NOT EXISTS hs"},
        {"Sequence", "HS", "ALTER SEQUENCE own_sq RENAME TO hs"},
        {"Stage", "HST", "CREATE STAGE hst"},
        {"Stage", "HST", "CREATE OR REPLACE STAGE hst"},
        {"Stage", "HST", "CREATE STAGE IF NOT EXISTS hst"},
        {"File_format", "HF", "CREATE FILE FORMAT hf TYPE = CSV"},
        {"File_format", "HF", "CREATE OR REPLACE FILE FORMAT hf TYPE = CSV"},
        {"Stream", "HSM", "CREATE STREAM hsm ON TABLE own"},
        {"Stream", "HSM", "CREATE OR REPLACE STREAM hsm ON TABLE own"},
        {"Function", "HFN():NUMBER(38,0)", "CREATE FUNCTION hfn() RETURNS INT AS '2'"},
        {"Function", "HFN():NUMBER(38,0)", "CREATE OR REPLACE FUNCTION hfn() RETURNS INT AS '2'"},
        {"Procedure", "HP():NUMBER(38,0)",
            "CREATE OR REPLACE PROCEDURE hp() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 2; END'"},
        {"Masking_policy", "HM", "CREATE OR REPLACE MASKING POLICY hm AS (x INT) RETURNS INT -> x"},
        {"Password_policy", "HPP", "CREATE OR REPLACE PASSWORD POLICY hpp"},
    };

    @BeforeEach
    public void createObjects() {
        prepare("CREATE TABLE t (a INT)", "CREATE TABLE h (a INT)", "INSERT INTO h VALUES (7)",
            "CREATE VIEW hv AS SELECT 1 a", "CREATE SEQUENCE hs", "CREATE STAGE hst", "CREATE FILE FORMAT hf TYPE = CSV",
            "CREATE STREAM hsm ON TABLE h", "CREATE FUNCTION hfn() RETURNS INT AS '1'",
            "CREATE PROCEDURE hp() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'",
            "CREATE MASKING POLICY hm AS (x INT) RETURNS INT -> x", "CREATE PASSWORD POLICY hpp", "CREATE TAG htg",
            "GRANT ALL ON SCHEMA d.s TO ROLE r1", "GRANT SELECT ON TABLE t TO ROLE r1");
        run("CREATE TABLE own (a INT)", "CREATE SEQUENCE own_sq");
    }

    @Test
    public void theNameOfAHiddenObjectIsTaken() {
        for (final String[] cell : TAKEN) {
            assertTakenByHidden(cell[0], cell[1], cell[2]);
        }
        asSystem();
        assertEquals("7", scalar("SELECT a FROM h"));
    }

    @Test
    public void aTemporaryTableDoesNotHideAHiddenOne() {
        assertEquals("Cannot create temporary object 'H' as a permanent object with the same name exists and user does "
            + "not have ownership privileges on the permanent object.", refusal("CREATE TEMPORARY TABLE h (a INT)"));
        run("CREATE TEMPORARY TABLE t (a INT)");
        assertEquals("0", scalar("SELECT COUNT(*) FROM t"));
    }

    @Test
    public void anObjectTheRoleKnowsAnswersForItself() {
        assertEquals("SQL compilation error:\nObject 'T' already exists.", refusal("CREATE TABLE t (a INT)"));
        run("CREATE TABLE IF NOT EXISTS t (a INT)");
        assertEquals("SQL compilation error:\nObject 'T' already exists as TABLE",
            refusal("CREATE VIEW t AS SELECT 1 a"));
        assertNeeds("OWNERSHIP", "TABLE", "T", "D.S.T", "CREATE OR REPLACE TABLE t (a INT)");
        assertEquals("SQL compilation error:\nObject 'HTG' already exists.", refusal("CREATE TAG htg"));
        assertNeeds("OWNERSHIP", "TAG", "HTG", "D.S.HTG", "CREATE OR REPLACE TAG htg");
    }

    @Test
    public void replacingAPolicyAsksThePrivilegeToCreateOneFirst() {
        prepare("REVOKE CREATE PASSWORD POLICY ON SCHEMA d.s FROM ROLE r1");
        assertNeeds("CREATE PASSWORD POLICY", "SCHEMA", "S", "D.S", "CREATE OR REPLACE PASSWORD POLICY hpp");
    }
}
