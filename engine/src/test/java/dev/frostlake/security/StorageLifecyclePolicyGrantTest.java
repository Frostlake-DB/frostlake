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
 * Privileges on a storage lifecycle policy, as documented: APPLY on the policy, beside the table's ownership, or the
 * account's APPLY STORAGE LIFECYCLE POLICY adds it to a table and drops it, and its owner passes it on.
 */
public class StorageLifecyclePolicyGrantTest extends UnprivilegedRoleTestSupport {

    private static final String ADD = "ALTER TABLE own ADD STORAGE LIFECYCLE POLICY slp ON (a)";
    private static final String DROP = "ALTER TABLE own DROP STORAGE LIFECYCLE POLICY";

    @BeforeEach
    public void createObjects() {
        prepare("CREATE STORAGE LIFECYCLE POLICY slp AS (x INT) RETURNS BOOLEAN -> x > 1",
            "GRANT CREATE TABLE ON SCHEMA d.s TO ROLE r1");
        run("CREATE TABLE own (a INT)");
    }

    private String grantsOnPolicy() {
        return String.valueOf(engine.executeQuery("SHOW GRANTS ON STORAGE LIFECYCLE POLICY slp ->> SELECT"
            + " LISTAGG(\"privilege\" || ' ' || \"granted_on\" || ' ' || \"name\" || ' ' || \"grantee_name\", ', ')"
            + " WITHIN GROUP (ORDER BY \"privilege\") FROM $1").getRows().get(0).getValue(0));
    }

    @Test
    public void applyOnThePolicyAddsAndDropsIt() {
        assertHidden("Storage lifecycle policy", "POLICY", "D.S.SLP", ADD);
        prepare("GRANT APPLY ON STORAGE LIFECYCLE POLICY slp TO ROLE r1");
        run(ADD, DROP, ADD);
        prepare("REVOKE APPLY ON STORAGE LIFECYCLE POLICY slp FROM ROLE r1");
        assertHidden("Storage lifecycle policy", "POLICY", "D.S.SLP", DROP);
        prepare("GRANT APPLY STORAGE LIFECYCLE POLICY ON ACCOUNT TO ROLE r1");
        run(DROP, ADD, "CREATE TABLE own2 (a INT) WITH STORAGE LIFECYCLE POLICY slp ON (a)");
    }

    @Test
    public void thePolicyTakesApplyAndOwnership() {
        asSystem();
        run("GRANT ALL PRIVILEGES ON STORAGE LIFECYCLE POLICY d.s.slp TO ROLE r1");
        assertEquals("APPLY STORAGE_LIFECYCLE_POLICY D.S.SLP R1, OWNERSHIP STORAGE_LIFECYCLE_POLICY D.S.SLP SYSADMIN",
            grantsOnPolicy());
        assertEquals("SQL compilation error:\nInvalid object type 'POLICY' for privilege 'USAGE'.",
            refusal("GRANT USAGE ON STORAGE LIFECYCLE POLICY slp TO ROLE r1"));
        run("GRANT OWNERSHIP ON STORAGE LIFECYCLE POLICY slp TO ROLE r1 REVOKE CURRENT GRANTS");
        assertEquals("OWNERSHIP STORAGE_LIFECYCLE_POLICY D.S.SLP R1", grantsOnPolicy());
        assertEquals("SQL compilation error:\nsyntax error line 1 at position 23 unexpected 'CYCLE'.",
            refusal("GRANT APPLY ON STORAGE CYCLE POLICY slp TO ROLE r1"));
        // The word stays a name.
        run("CREATE TABLE storage (lifecycle INT)", "GRANT SELECT ON storage TO ROLE r1", "SHOW GRANTS ON storage");
    }
}
