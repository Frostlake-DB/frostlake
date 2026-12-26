/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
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
 * Who changes the tables an interactive warehouse keeps warm: MANAGE ATTACHED TABLES lets a role attach and detach
 * them and nothing else, and MODIFY lets it too (documented). The privilege is a warehouse's alone.
 */
public class InteractiveWarehouseTablesPrivilegeTest extends UnprivilegedRoleTestSupport {

    @BeforeEach
    public void createObjects() {
        prepare("CREATE TABLE d.s.t (a INT)", "CREATE INTERACTIVE WAREHOUSE iw", "USE WAREHOUSE compute_wh",
            "GRANT SELECT ON TABLE d.s.t TO ROLE r1", "GRANT USAGE ON WAREHOUSE iw TO ROLE r1");
    }

    private Object tables() {
        asSystem();
        final Object listed = engine.executeQuery("SHOW WAREHOUSES LIKE 'IW' ->> SELECT \"tables\" FROM $1").getRows()
            .get(0).getValue(0);
        as("R1");
        return listed;
    }

    @Test
    public void thePrivilegeAttachesAndDetachesAndDoesNothingElse() {
        assertNeeds("MODIFY", "WAREHOUSE", "IW", "IW", "ALTER WAREHOUSE iw ADD TABLES (d.s.t)");
        prepare("GRANT MANAGE ATTACHED TABLES ON WAREHOUSE iw TO ROLE r1");
        run("ALTER WAREHOUSE iw ADD TABLES (d.s.t)");
        assertEquals("D.S.T", tables());
        run("ALTER WAREHOUSE iw DROP TABLES (d.s.t)");
        assertEquals(null, tables());
        assertNeeds("MODIFY", "WAREHOUSE", "IW", "IW", "ALTER WAREHOUSE iw SET COMMENT = 'x'");
        assertNeeds("OPERATE", "WAREHOUSE", "IW", "IW", "ALTER WAREHOUSE iw SUSPEND");
        prepare("REVOKE MANAGE ATTACHED TABLES ON WAREHOUSE iw FROM ROLE r1",
            "GRANT MODIFY ON WAREHOUSE iw TO ROLE r1");
        run("ALTER WAREHOUSE iw ADD TABLES (d.s.t)");
        assertEquals("D.S.T", tables());
    }

    @Test
    public void itIsGrantedOnAWarehouseAndListedByItsWords() {
        asSystem();
        run("GRANT MONITOR, MANAGE ATTACHED TABLES ON WAREHOUSE iw TO ROLE r1 WITH GRANT OPTION");
        assertEquals("[MANAGE ATTACHED TABLES, true]", engine.executeQuery("SHOW GRANTS ON WAREHOUSE iw ->> SELECT"
            + " \"privilege\", \"grant_option\" FROM $1 WHERE \"privilege\" LIKE 'MANAGE%'").getRows().get(0).getValues()
            .toString());
        assertEquals("SQL compilation error:\nInvalid object type 'TABLE' for privilege 'MANAGE ATTACHED TABLES'.",
            refusal("GRANT MANAGE ATTACHED TABLES ON TABLE d.s.t TO ROLE r1"));
        assertEquals("SQL compilation error:\nInvalid object type 'ACCOUNT' for privilege 'MANAGE ATTACHED TABLES'.",
            refusal("GRANT MANAGE ATTACHED TABLES ON ACCOUNT TO ROLE r1"));
        // The account's own MANAGE privileges read as before, and so does a table of the word's name.
        run("GRANT MANAGE GRANTS ON ACCOUNT TO ROLE r1", "CREATE TABLE attached (attached INT, tables INT)",
            "GRANT SELECT ON attached TO ROLE r1");
        assertEquals("SQL compilation error:\nsyntax error line 1 at position 13 unexpected 'ATTACHED'.",
            refusal("GRANT MANAGE ATTACHED ON WAREHOUSE iw TO ROLE r1"));
    }

    @Test
    public void theFallbackWarehouseTakesOverOnlyForARoleThatMayUseIt() {
        prepare("CREATE WAREHOUSE fb", "ALTER WAREHOUSE iw SET FALLBACK_WAREHOUSE = fb STATEMENT_TIMEOUT_IN_SECONDS = 1");
        run("USE WAREHOUSE iw");
        assertEquals("Statement reached its statement or warehouse timeout of 1 second(s) and was canceled.",
            refusal("SELECT SYSTEM$WAIT(3600)"));
        prepare("GRANT USAGE ON WAREHOUSE fb TO ROLE r1");
        run("USE WAREHOUSE iw", "SELECT SYSTEM$WAIT(2)");
    }
}
