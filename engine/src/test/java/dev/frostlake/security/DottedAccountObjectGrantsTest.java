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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An object of the account has a name of one part, a dot in it included: SHOW GRANTS spells the warehouse
 * {@code "my.wh"} as one quoted name, where a schema's object reads part by part.
 */
public class DottedAccountObjectGrantsTest extends UnprivilegedRoleTestSupport {

    private String names(final String listing, final String where) {
        return String.valueOf(engine.executeQuery(listing + " ->> SELECT LISTAGG(DISTINCT \"granted_on\" || ' ' ||"
            + " \"name\", ', ') WITHIN GROUP (ORDER BY \"granted_on\" || ' ' || \"name\") FROM $1 WHERE " + where)
            .getRows().get(0).getValue(0));
    }

    @Test
    public void aDotInAnAccountObjectsNameSplitsNothing() {
        asSystem();
        run("CREATE WAREHOUSE \"my.wh\"", "CREATE DATABASE \"my.db\"", "CREATE SCHEMA \"my.db\".\"s.c\"",
            "CREATE TABLE \"my.db\".\"s.c\".\"t.x\" (a INT)", "CREATE USER \"u.v\"",
            "CREATE NOTIFICATION INTEGRATION \"n.i\" TYPE = EMAIL ENABLED = TRUE",
            "CREATE NETWORK POLICY \"np.x\" ALLOWED_IP_LIST = ('1.2.3.4')",
            "GRANT USAGE ON WAREHOUSE \"my.wh\" TO ROLE r1", "GRANT USAGE ON DATABASE \"my.db\" TO ROLE r1",
            "GRANT USAGE ON SCHEMA \"my.db\".\"s.c\" TO ROLE r1",
            "GRANT SELECT ON TABLE \"my.db\".\"s.c\".\"t.x\" TO ROLE r1",
            "GRANT USAGE ON INTEGRATION \"n.i\" TO ROLE r1", "GRANT MONITOR ON USER \"u.v\" TO ROLE r1",
            "USE SCHEMA d.s");
        assertEquals("DATABASE \"my.db\", INTEGRATION \"n.i\", SCHEMA \"my.db\".\"s.c\", TABLE \"my.db\".\"s.c\".\"t.x\","
            + " USER \"u.v\", WAREHOUSE \"my.wh\"", names("SHOW GRANTS TO ROLE r1", "CONTAINS(\"name\", '\"')"));
        for (final String[] cell : new String[][] {{"WAREHOUSE", "\"my.wh\""}, {"DATABASE", "\"my.db\""},
            {"INTEGRATION", "\"n.i\""}, {"USER", "\"u.v\""}}) {
            assertEquals(cell[0] + " " + cell[1], names("SHOW GRANTS ON " + cell[0] + " " + cell[1], "TRUE"));
        }
        assertEquals("NETWORK_POLICY \"np.x\"", names("SHOW GRANTS ON NETWORK POLICY \"np.x\"", "TRUE"));
        assertEquals("SCHEMA \"my.db\".\"s.c\"", names("SHOW GRANTS ON SCHEMA \"my.db\".\"s.c\"", "TRUE"));
    }

    @Test
    public void aWarehouseIsNoObjectOfTheDatabaseItsNameStartsWith() {
        asSystem();
        run("CREATE WAREHOUSE \"D.WH\"", "CREATE DATABASE ROLE d.dr", "USE SCHEMA d.s");
        assertEquals("SQL compilation error:\nPrivileges on objects of the account cannot be granted to database role"
            + " D.DR.", refusal("GRANT USAGE ON WAREHOUSE \"D.WH\" TO DATABASE ROLE d.dr"));
    }
}
