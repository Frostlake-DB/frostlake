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

package dev.frostlake.dml;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A MERGE reads a dynamic table or a materialized view named as its source as a query reads it: by its plain or its
 * qualified name, under an alias or none.
 */
public class MergeDerivedTableSourceTest extends BaseDatabaseTest {

    @BeforeEach
    public void createTables() {
        engine.execute("CREATE TABLE base (id INT, v VARCHAR)");
        engine.execute("INSERT INTO base VALUES (1, 'one'), (2, 'two')");
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = compute_wh AS "
            + "SELECT id, v FROM base");
        engine.execute("CREATE MATERIALIZED VIEW mv AS SELECT id, v FROM base");
        engine.execute("CREATE TABLE x (id INT, v VARCHAR)");
        engine.execute("INSERT INTO x VALUES (1, 'old'), (9, 'kept')");
    }

    private void requireMerged(final String source, final String alias, final String expected) {
        final Row counts = engine.executeQuery("MERGE INTO x USING " + source + " ON x.id = " + alias
            + ".id WHEN MATCHED THEN UPDATE SET v = " + alias + ".v WHEN NOT MATCHED THEN INSERT VALUES (" + alias
            + ".id, " + alias + ".v)").getRows().get(0);
        assertEquals("1", String.valueOf(counts.getValue(0)), source);
        assertEquals("1", String.valueOf(counts.getValue(1)), source);
        assertEquals(expected, engine.executeQuery(
            "SELECT LISTAGG(id || '=' || v, ',') WITHIN GROUP (ORDER BY id) FROM x").getRows().get(0).getValue(0));
        engine.execute("DELETE FROM x WHERE id = 2");
    }

    @Test
    public void aDynamicTableIsReadUnderEachOfItsNames() {
        requireMerged("dt", "dt", "1=one,2=two,9=kept");
        requireMerged("dt s", "s", "1=one,2=two,9=kept");
        requireMerged("test_schema.dt AS s", "s", "1=one,2=two,9=kept");
        requireMerged("test_db.test_schema.dt", "dt", "1=one,2=two,9=kept");
        requireMerged("IDENTIFIER('dt') s", "s", "1=one,2=two,9=kept");
    }

    @Test
    public void aDynamicTableAnswersItsLastRefresh() {
        engine.execute("UPDATE base SET v = v || '!'");
        requireMerged("dt", "dt", "1=one,2=two,9=kept");
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        requireMerged("dt", "dt", "1=one!,2=two!,9=kept");
    }

    @Test
    public void aQualifiedSourceAnswersToItsOwnName() {
        engine.execute("CREATE VIEW vw AS SELECT id, v FROM base");
        for (final String source : new String[] {"base", "vw", "dt", "mv"}) {
            requireMerged("test_schema." + source, source, "1=one,2=two,9=kept");
            requireMerged("test_db.test_schema." + source, source, "1=one,2=two,9=kept");
        }
    }

    @Test
    public void anExplainOfTheMergeWritesNothing() {
        assertFalse(engine.executeQuery("EXPLAIN MERGE INTO x USING dt ON x.id = dt.id WHEN NOT MATCHED THEN "
            + "INSERT VALUES (dt.id, dt.v)").getRows().isEmpty());
        assertEquals("2", String.valueOf(engine.executeQuery("SELECT COUNT(*) FROM x").getRows().get(0).getValue(0)));
    }

    @Test
    public void aMaterializedViewIsRead() {
        requireMerged("mv", "mv", "1=one,2=two,9=kept");
        requireMerged("test_db.test_schema.mv AS s", "s", "1=one,2=two,9=kept");
    }
}
