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
 * A dynamic table's refresh reads with its owner's rights, and a refresh that finds no input changed reads nothing -
 * but an owner that lost SELECT on what the query names is refused all the same: the refresh then reads the query,
 * which refuses it as a refresh over changed inputs is refused.
 */
public class DynamicTableRefreshPrivilegeTest extends UnprivilegedRoleTestSupport {

    private String statistics() {
        return String.valueOf(query("ALTER DYNAMIC TABLE dt REFRESH").getRows().get(0).getValue(1));
    }

    @Test
    public void anOwnerThatLostSelectOnAnUnchangedInputIsRefusedTheRefresh() {
        run("CREATE TABLE base (a INT)", "INSERT INTO base VALUES (1), (2)", "CREATE WAREHOUSE IF NOT EXISTS rp_wh",
            "GRANT USAGE ON WAREHOUSE rp_wh TO ROLE r1", "GRANT SELECT ON TABLE base TO ROLE r1",
            "GRANT CREATE DYNAMIC TABLE ON SCHEMA d.s TO ROLE r1");
        as("R1");
        run("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = rp_wh REFRESH_MODE = INCREMENTAL AS"
            + " SELECT a FROM base");
        assertEquals("No new data", statistics());
        prepare("REVOKE SELECT ON TABLE base FROM ROLE r1");
        final String unchanged = refusal("ALTER DYNAMIC TABLE dt REFRESH");
        prepare("INSERT INTO base VALUES (3)");
        assertEquals(refusal("ALTER DYNAMIC TABLE dt REFRESH"), unchanged,
            "refused over unchanged inputs as over changed ones");
        assertEquals("SQL compilation error:\nObject 'D.S.BASE' does not exist or not authorized. Your primary role R1"
            + " must have at least one privilege granted on TABLE D.S.BASE.", unchanged);
        prepare("GRANT SELECT ON TABLE base TO ROLE r1");
        assertEquals("{\"insertedRows\":1,\"copiedRows\":0,\"deletedRows\":0}", statistics());
        assertEquals("3", scalar("SELECT COUNT(*) FROM dt"));
    }
}
