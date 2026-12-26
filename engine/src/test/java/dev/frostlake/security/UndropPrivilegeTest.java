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
 * UNDROP needs OWNERSHIP of the object it restores, as DROP needs it, and the privilege to create its kind where it
 * returns to. A refused UNDROP leaves the dropped version for its owner to restore.
 */
public class UndropPrivilegeTest extends UnprivilegedRoleTestSupport {

    @Test
    public void aSchemasObjectsAreRestoredByTheirOwner() {
        run("CREATE TABLE t (a INT)", "INSERT INTO t VALUES (7)", "CREATE TAG g",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "GRANT CREATE TABLE, CREATE TAG, CREATE DYNAMIC TABLE ON SCHEMA d.s TO ROLE r1",
            "DROP DYNAMIC TABLE dt", "DROP TABLE t", "DROP TAG g");
        as("R1");
        assertNeeds("OWNERSHIP", "TABLE", "T", "D.S.T", "UNDROP TABLE t");
        assertNeeds("OWNERSHIP", "TAG", "G", "D.S.G", "UNDROP TAG g");
        assertNeeds("OWNERSHIP", "DYNAMIC_TABLE", "DT", "D.S.DT", "UNDROP DYNAMIC TABLE dt");
        asSystem();
        run("UNDROP TABLE t", "UNDROP TAG g", "UNDROP DYNAMIC TABLE dt");
        assertEquals("7", scalar("SELECT a FROM t"));
        assertEquals("7", scalar("SELECT a FROM dt"));
    }

    @Test
    public void anOwnerNeedsToCreateInTheSchemaToo() {
        run("GRANT CREATE TABLE ON SCHEMA d.s TO ROLE r1");
        as("R1");
        run("CREATE TABLE t (a INT)", "INSERT INTO t VALUES (3)", "DROP TABLE t", "UNDROP TABLE t", "DROP TABLE t");
        prepare("REVOKE CREATE TABLE ON SCHEMA d.s FROM ROLE r1");
        assertNeeds("CREATE TABLE", "SCHEMA", "S", "D.S", "UNDROP TABLE t");
        prepare("GRANT CREATE TABLE ON SCHEMA d.s TO ROLE r1");
        run("UNDROP TABLE t");
        assertEquals("3", scalar("SELECT a FROM t"));
    }

    @Test
    public void aSchemaAndADatabaseAreRestoredByTheirOwner() {
        run("CREATE SCHEMA d.gone", "DROP SCHEMA d.gone", "CREATE DATABASE lost", "DROP DATABASE lost",
            "GRANT CREATE SCHEMA ON DATABASE d TO ROLE r1", "GRANT CREATE DATABASE ON ACCOUNT TO ROLE r1",
            "USE SCHEMA d.s");
        as("R1");
        assertNeeds("OWNERSHIP", "SCHEMA", "GONE", "D.GONE", "UNDROP SCHEMA d.gone");
        assertNeeds("OWNERSHIP", "DATABASE", "LOST", "LOST", "UNDROP DATABASE lost");
        run("CREATE SCHEMA d.own", "DROP SCHEMA d.own", "UNDROP SCHEMA d.own", "DROP SCHEMA d.own",
            "CREATE DATABASE owned", "DROP DATABASE owned", "UNDROP DATABASE owned", "DROP DATABASE owned");
        prepare("REVOKE CREATE SCHEMA ON DATABASE d FROM ROLE r1", "REVOKE CREATE DATABASE ON ACCOUNT FROM ROLE r1");
        assertNeeds("CREATE SCHEMA", "DATABASE", "D", "D", "UNDROP SCHEMA d.own");
        assertNeedsOnAccount("CREATE DATABASE", "UNDROP DATABASE owned");
        prepare("GRANT CREATE SCHEMA ON DATABASE d TO ROLE r1", "GRANT CREATE DATABASE ON ACCOUNT TO ROLE r1");
        run("UNDROP SCHEMA d.own", "UNDROP DATABASE owned");
        asSystem();
        run("UNDROP SCHEMA d.gone", "UNDROP DATABASE lost");
    }
}
