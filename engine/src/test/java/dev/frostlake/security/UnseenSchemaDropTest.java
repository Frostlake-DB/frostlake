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
 * A DROP of an object in a schema the role neither uses nor sees names the schema as one that is not there, whether the
 * object is there or not, and whatever kind holds its name: the answer tells nothing of what the schema holds. The
 * schema is refused as a missing one is, IF EXISTS or not; the object's owner still drops it.
 */
public class UnseenSchemaDropTest extends UnprivilegedRoleTestSupport {

    private static final String NO_SCHEMA = "SQL compilation error:\nSchema 'D.HIDDEN' does not exist or not authorized."
        + " Your primary role R1 must have USAGE or any other privilege granted on SCHEMA D.HIDDEN.";

    @BeforeEach
    public void createObjects() {
        prepare("CREATE SCHEMA d.hidden", "USE SCHEMA d.s", "CREATE TABLE d.hidden.t (a INT)",
            "CREATE VIEW d.hidden.v AS SELECT 1 AS a", "CREATE SEQUENCE d.hidden.sq", "CREATE STAGE d.hidden.st",
            "CREATE FILE FORMAT d.hidden.ff TYPE = CSV", "CREATE TASK d.hidden.tk SCHEDULE = '60 MINUTE' AS SELECT 1",
            "CREATE STREAM d.hidden.strm ON TABLE d.hidden.t", "CREATE DYNAMIC TABLE d.hidden.dt TARGET_LAG = '1 day'"
                + " WAREHOUSE = compute_wh AS SELECT a FROM d.hidden.t");
    }

    @Test
    public void anObjectThatIsThereReadsAsOneThatIsNot() {
        for (final String[] kind : new String[][] {{"TABLE", "t"}, {"TABLE", "v"}, {"VIEW", "v"}, {"VIEW", "t"},
            {"SEQUENCE", "sq"}, {"STAGE", "st"}, {"FILE FORMAT", "ff"}, {"TASK", "tk"}, {"STREAM", "strm"},
            {"DYNAMIC TABLE", "dt"}}) {
            for (final String name : new String[] {kind[1], "nosuch"}) {
                for (final String place : new String[] {"d.hidden.", "hidden."}) {
                    for (final String ifExists : new String[] {" ", " IF EXISTS "}) {
                        final String sql = "DROP " + kind[0] + ifExists + place + name;
                        assertEquals(NO_SCHEMA, refusal(sql), sql);
                    }
                }
            }
        }
        assertEquals(NO_SCHEMA.replace("HIDDEN", "NOSUCH"), refusal("DROP TABLE d.nosuch.t"));
        assertEquals(NO_SCHEMA.replace("HIDDEN", "NOSUCH"), refusal("DROP TABLE IF EXISTS d.nosuch.t"));
    }

    @Test
    public void aRoleThatUsesTheSchemaIsToldOfTheTable() {
        prepare("GRANT USAGE ON SCHEMA d.hidden TO ROLE r1");
        assertHidden("Table", "TABLE", "D.HIDDEN.T", "DROP TABLE d.hidden.t");
        assertHidden("Table", "TABLE", "D.HIDDEN.NOSUCH", "DROP TABLE d.hidden.nosuch");
        run("DROP TABLE IF EXISTS d.hidden.t", "DROP TABLE IF EXISTS d.hidden.nosuch");
        asSystem();
        assertEquals(1, engine.executeQuery("SHOW TABLES LIKE 'T' IN SCHEMA d.hidden").getRows().size());
    }

    @Test
    public void theOwnerOfATableDropsItWhereItIs() {
        prepare("GRANT OWNERSHIP ON TABLE d.hidden.t TO ROLE r1");
        run("DROP TABLE d.hidden.t");
    }
}
