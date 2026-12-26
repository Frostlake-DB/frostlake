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
 * What describes an object - its columns, its definition, its tags, the grants on it - describes none to a role that
 * holds no privilege on it: the refusal is the one a missing object gets, in the kind the statement names. Any
 * privilege on the object is enough to describe it. Engine only: the live account allows no CREATE ROLE or GRANT.
 */
public class HiddenObjectDescriptionTest extends UnprivilegedRoleTestSupport {

    /** The noun the refusal opens with, the name it gives and the statement over a hidden object. */
    private static final String[][] COLUMNS = {
        {"View", "D.S.V", "SHOW COLUMNS IN VIEW d.s.v"},
        {"Table", "D.S.V", "SHOW COLUMNS IN TABLE d.s.v"},
        {"View", "D.S.MV", "SHOW COLUMNS IN VIEW d.s.mv"},
        {"Table", "MV", "SHOW COLUMNS IN TABLE mv"},
        {"Table", "DT", "SHOW COLUMNS IN TABLE dt"},
        {"Table", "ST", "SHOW COLUMNS IN TABLE st"},
        {"Materialized view", "MV", "DESCRIBE MATERIALIZED VIEW mv"},
        {"Table", "MV", "DESCRIBE TABLE mv"},
    };

    private static final String[][] DEFINITIONS = {
        {"View", "MV", "SELECT GET_DDL('VIEW', 'mv')"},
        {"Materialized view", "MV", "SELECT GET_DDL('MATERIALIZED_VIEW', 'mv')"},
        {"Dynamic table", "D.S.DT", "SELECT GET_DDL('DYNAMIC_TABLE', 'dt')"},
        {"Table", "DT", "SELECT GET_DDL('TABLE', 'dt')"},
    };

    private static final String[][] GRANTS = {
        {"View", "D.S.V", "SHOW GRANTS ON VIEW v"},
        {"Materialized view", "D.S.MV", "SHOW GRANTS ON VIEW mv"},
        {"Materialized view", "D.S.MV", "SHOW GRANTS ON TABLE mv"},
        {"Materialized view", "D.S.MV", "SHOW GRANTS ON MATERIALIZED VIEW mv"},
        {"Dynamic table", "D.S.DT", "SHOW GRANTS ON TABLE dt"},
        {"Dynamic table", "D.S.DT", "SHOW GRANTS ON DYNAMIC TABLE dt"},
    };

    private void prepareRelations() {
        prepare("CREATE TABLE t (a INT)", "CREATE VIEW v AS SELECT a FROM t",
            "CREATE MATERIALIZED VIEW mv AS SELECT a FROM t",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 day' WAREHOUSE = compute_wh AS SELECT a FROM t",
            "CREATE STREAM st ON TABLE t");
    }

    /** The statements answer no row before the grants and at least one after them. */
    private void hiddenThenSeen(final String[][] cells) {
        prepareRelations();
        for (final String[] cell : cells) {
            assertHidden(cell[0], "TABLE", cell[1], cell[2]);
        }
        prepare("GRANT REFERENCES ON VIEW v TO ROLE r1", "GRANT REFERENCES ON VIEW mv TO ROLE r1",
            "GRANT MONITOR ON DYNAMIC TABLE dt TO ROLE r1", "GRANT SELECT ON STREAM st TO ROLE r1");
        for (final String[] cell : cells) {
            assertEquals(false, query(cell[2]).getRows().isEmpty(), cell[2]);
        }
    }

    @Test
    public void aRelationsColumns() {
        hiddenThenSeen(COLUMNS);
    }

    @Test
    public void aRelationsDefinition() {
        hiddenThenSeen(DEFINITIONS);
    }

    @Test
    public void theGrantsOnARelation() {
        hiddenThenSeen(GRANTS);
    }

    private static String references(final String name, final String domain) {
        return "SELECT tag_name, tag_value FROM TABLE(INFORMATION_SCHEMA.TAG_REFERENCES('" + name + "', '" + domain
            + "'))";
    }

    @Test
    public void theTagsOfARelationASchemaAndADatabase() {
        prepareRelations();
        prepare("CREATE TAG tg", "CREATE SCHEMA d.o", "CREATE DATABASE dd", "USE SCHEMA d.s",
            "ALTER DYNAMIC TABLE dt SET TAG tg = 'one'", "ALTER SCHEMA d.o SET TAG tg = 'two'",
            "ALTER DATABASE dd SET TAG d.s.tg = 'three'");
        final String relation = references("d.s.dt", "DYNAMIC TABLE");
        final String schema = references("d.o", "SCHEMA");
        final String database = references("dd", "DATABASE");
        assertHidden("Dynamic table", "TABLE", "D.S.DT", relation);
        final String unused = " does not exist or not authorized. Your primary role R1 must have USAGE or any other "
            + "privilege granted on ";
        assertEquals("SQL compilation error:\nSchema 'D.O'" + unused + "SCHEMA D.O.", refusal(schema));
        assertEquals("SQL compilation error:\nDatabase 'DD'" + unused + "DATABASE DD.", refusal(database));
        prepare("GRANT MONITOR ON DYNAMIC TABLE dt TO ROLE r1", "GRANT MONITOR ON SCHEMA d.o TO ROLE r1",
            "GRANT MONITOR ON DATABASE dd TO ROLE r1");
        assertEquals("[TG, one]", String.valueOf(query(relation).getRows().get(0).getValues()));
        assertEquals("[TG, two]", String.valueOf(query(schema).getRows().get(0).getValues()));
        assertEquals("[TG, three]", String.valueOf(query(database).getRows().get(0).getValues()));
    }

    /** The body of a view the role does not know is not opened, so its own fault is not told. */
    @Test
    public void theFaultOfAHiddenViewsBody() {
        prepare("CREATE TABLE gone (a INT)", "CREATE VIEW broken AS SELECT a FROM gone", "DROP TABLE gone");
        final String sql = "SELECT * FROM IDENTIFIER('broken') AT(OFFSET => 0)";
        assertHidden("Object", "TABLE", "BROKEN", sql);
        prepare("GRANT SELECT ON VIEW broken TO ROLE r1");
        assertEquals(refusal("SELECT * FROM IDENTIFIER('broken')"), refusal(sql));
        assertEquals(true, refusal(sql).contains("Failure during expansion of view 'BROKEN'"), refusal(sql));
    }
}
