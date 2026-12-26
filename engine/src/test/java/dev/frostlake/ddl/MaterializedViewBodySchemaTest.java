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
package dev.frostlake.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A materialized view created in another schema than the session's reads the bare names of its body in its own
 * schema, as a view does: a table only its schema holds is found, and of two tables of one name the view's schema's
 * is read.
 */
public class MaterializedViewBodySchemaTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE SCHEMA s2");
        engine.execute("CREATE TABLE s2.t2 (a INT)");
        engine.execute("INSERT INTO s2.t2 VALUES (7)");
        // A new schema becomes the session's: the views below are created from another one.
        engine.execute("USE SCHEMA test_schema");
    }

    private List<String> column(final String sql, final int index) {
        final List<String> values = new ArrayList<>();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            values.add(String.valueOf(row.getValue(index)));
        }
        return values;
    }

    @Test
    public void aTableOfTheViewsSchemaIsFoundFromAnotherSchema() {
        engine.execute("CREATE MATERIALIZED VIEW test_db.s2.mv AS SELECT * FROM t2");
        assertEquals(List.of("7"), column("SELECT a FROM s2.mv", 0));
    }

    @Test
    public void theViewsSchemaIsReadAheadOfTheSessions() {
        engine.execute("CREATE MATERIALIZED VIEW test_db.s2.mv AS SELECT * FROM t2");
        engine.execute("CREATE TABLE t2 (a INT, zz INT)");
        engine.execute("INSERT INTO t2 VALUES (1, 2)");
        engine.execute("CREATE OR REPLACE MATERIALIZED VIEW test_db.s2.mv AS SELECT * FROM t2");
        assertEquals(List.of("A"), column("DESCRIBE VIEW test_db.s2.mv", 0));
        assertEquals(List.of("7"), column("SELECT * FROM s2.mv", 0));
    }

    @Test
    public void aSchemaQualifiedViewNameReadsItsSchemaToo() {
        engine.execute("CREATE TABLE t2 (a INT, zz INT)");
        engine.execute("CREATE MATERIALIZED VIEW s2.mv AS SELECT * FROM t2");
        assertEquals(List.of("A"), column("DESCRIBE VIEW s2.mv", 0));
    }
}
