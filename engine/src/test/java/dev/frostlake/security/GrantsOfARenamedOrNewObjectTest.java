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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What is granted on an object goes with it to its new name, and an object created under the name of one that was
 * dropped, or a semantic view that replaces another without COPY GRANTS, starts with nothing granted. Engine only: the
 * live account allows no CREATE ROLE or GRANT.
 */
public class GrantsOfARenamedOrNewObjectTest extends UnprivilegedRoleTestSupport {

    private static final String BODY = " TABLES (t PRIMARY KEY (a)) METRICS (t.m AS COUNT(a))";

    /** What R1 holds on objects of a kind, as "PRIVILEGE NAME". */
    private String held(final String kind) {
        asSystem();
        final StringBuilder out = new StringBuilder();
        for (final Row row : query("SHOW GRANTS TO ROLE r1").getRows()) {
            if (kind.equals(String.valueOf(row.getValue(2)))) {
                out.append(out.length() == 0 ? "" : ",").append(row.getValue(1)).append(' ').append(row.getValue(3));
            }
        }
        return out.toString();
    }

    @Test
    public void whatIsGrantedOnAUserFollowsItsRename() {
        prepare("CREATE USER ann", "GRANT MONITOR ON USER ann TO ROLE r1");
        assertEquals("MONITOR ANN", held("USER"));
        run("ALTER USER ann RENAME TO anna");
        assertEquals("MONITOR ANNA", held("USER"));
        // A user that takes the old name is another user.
        run("CREATE USER ann");
        assertEquals("MONITOR ANNA", held("USER"));
        run("REVOKE MONITOR ON USER anna FROM ROLE r1");
        assertEquals("", held("USER"));
    }

    @Test
    public void whatIsGrantedOnAContactFollowsItsRename() {
        prepare("CREATE CONTACT c URL = 'https://example.com'", "CREATE SCHEMA d.o", "USE SCHEMA d.s",
            "GRANT APPLY ON CONTACT c TO ROLE r1");
        asSystem();
        run("ALTER CONTACT c RENAME TO c2");
        assertEquals("APPLY D.S.C2", held("CONTACT"));
        run("ALTER CONTACT c2 RENAME TO d.o.c3");
        assertEquals("APPLY D.O.C3", held("CONTACT"));
        run("CREATE CONTACT c URL = 'https://example.com'");
        assertEquals("APPLY D.O.C3", held("CONTACT"));
    }

    @Test
    public void anObjectUnderADroppedOnesNameHasNoneOfItsGrants() {
        prepare("CREATE TABLE t (a INT, b VARCHAR)");
        final String[][] cells = {
            {"TAG", "APPLY", ""},
            {"CORTEX SEARCH SERVICE", "USAGE",
                " ON b WAREHOUSE = compute_wh TARGET_LAG = '1 day' AS SELECT b FROM t"},
            {"SEMANTIC VIEW", "SELECT", BODY},
            {"CONTACT", "APPLY", " URL = 'https://example.com'"},
        };
        for (final String[] cell : cells) {
            final String kind = cell[0].replace(' ', '_');
            prepare("CREATE " + cell[0] + " o" + cell[2], "GRANT " + cell[1] + " ON " + cell[0] + " o TO ROLE r1");
            assertEquals(cell[1] + " D.S.O", held(kind));
            run("DROP " + cell[0] + " o", "CREATE " + cell[0] + " o" + cell[2]);
            assertEquals("", held(kind), kind);
            run("DROP " + cell[0] + " o");
        }
    }

    @Test
    public void anUndroppedTagHasItsGrantsAgain() {
        prepare("CREATE TAG o", "GRANT APPLY ON TAG o TO ROLE r1", "DROP TAG o", "UNDROP TAG o");
        assertEquals("APPLY D.S.O", held("TAG"));
    }

    @Test
    public void aReplacedSemanticViewsGrantsAreCopiedOnRequestAlone() {
        prepare("CREATE TABLE t (a INT)", "CREATE SEMANTIC VIEW o" + BODY,
            "GRANT SELECT ON SEMANTIC VIEW o TO ROLE r1");
        asSystem();
        run("CREATE OR REPLACE SEMANTIC VIEW o" + BODY + " COPY GRANTS");
        assertEquals("SELECT D.S.O", held("SEMANTIC_VIEW"));
        run("CREATE OR REPLACE SEMANTIC VIEW o" + BODY);
        assertEquals("", held("SEMANTIC_VIEW"));
    }

    @Test
    public void aContactAndASemanticViewAreRenamedWhereTheRoleMayCreateOne() {
        final String[][] cells = {{"CONTACT", " URL = 'https://example.com'", "Contact"},
            {"SEMANTIC VIEW", BODY, "Semantic_view"}};
        prepare("CREATE TABLE t (a INT)", "CREATE SCHEMA d.o", "GRANT USAGE ON SCHEMA d.o TO ROLE r1",
            "USE SCHEMA d.s");
        for (final String[] cell : cells) {
            prepare("CREATE " + cell[0] + " mine" + cell[1], "CREATE " + cell[0] + " hidden" + cell[1],
                "GRANT OWNERSHIP ON " + cell[0] + " mine TO ROLE r1");
            final String rename = "ALTER " + cell[0] + " mine RENAME TO ";
            assertNeeds("CREATE " + cell[0], "SCHEMA", "O", "D.O", rename + "d.o.moved");
            assertNeeds("CREATE " + cell[0], "SCHEMA", "S", "D.S", rename + "other");
            assertTakenByHidden(cell[2], "HIDDEN", rename + "hidden");
            prepare("GRANT CREATE " + cell[0] + " ON SCHEMA d.o TO ROLE r1");
            run(rename + "d.o.moved", "DROP " + cell[0] + " d.o.moved");
        }
    }
}
