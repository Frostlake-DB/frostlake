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
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * A view is not replaced by a body that reads the view itself, directly or through another view: the statement is
 * refused, and the view there stands as it was. A body that only names a common table expression like the view, and a RECURSIVE view's, are taken.
 */
public class ViewReplacedByItselfTest extends BaseDatabaseTest {

    private static final String REFUSAL = "SQL compilation error: \nView definition refers to view being defined: SV";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE u (a INT)");
        engine.execute("INSERT INTO u VALUES (1), (2)");
        engine.execute("CREATE VIEW sv AS SELECT a FROM u");
    }

    private String refusalOf(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    private List<String> column(final String sql) {
        final List<String> values = new ArrayList<>();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            values.add(String.valueOf(row.getValue(0)));
        }
        return values;
    }

    @Test
    public void theReplacementIsRefusedAndTheViewStands() {
        assertEquals(REFUSAL, refusalOf("CREATE OR REPLACE VIEW sv AS SELECT * FROM sv"));
        assertEquals(List.of("1", "2"), column("SELECT a FROM sv ORDER BY a"));
    }

    @Test
    public void theViewNamedInFullOrInASubqueryIsRefusedAlike() {
        assertEquals(REFUSAL, refusalOf("CREATE OR REPLACE VIEW sv AS SELECT * FROM test_schema.sv"));
        assertEquals(REFUSAL,
            refusalOf("CREATE OR REPLACE VIEW sv AS SELECT a FROM u WHERE a IN (SELECT a FROM sv)"));
        assertEquals(List.of("1", "2"), column("SELECT a FROM sv ORDER BY a"));
    }

    @Test
    public void aBodyReadingAViewThatReadsTheViewIsRefused() {
        engine.execute("CREATE VIEW sw AS SELECT * FROM sv");
        assertEquals(REFUSAL, refusalOf("CREATE OR REPLACE VIEW sv AS SELECT * FROM sw"));
        assertEquals(List.of("1", "2"), column("SELECT a FROM sv ORDER BY a"));
        assertEquals(List.of("1", "2"), column("SELECT a FROM sw ORDER BY a"));
        // A view between the two is followed too.
        engine.execute("CREATE VIEW sx AS SELECT a FROM sw WHERE a > 0");
        assertEquals(REFUSAL, refusalOf("CREATE OR REPLACE VIEW sv AS SELECT a FROM u WHERE a IN (SELECT a FROM sx)"));
        assertEquals(List.of("1", "2"), column("SELECT a FROM sv ORDER BY a"));
    }

    @Test
    public void theViewAlteredOntoItselfIsRefused() {
        assertEquals(REFUSAL, refusalOf("CREATE OR ALTER VIEW sv AS SELECT * FROM sv"));
        assertEquals(List.of("1", "2"), column("SELECT a FROM sv ORDER BY a"));
    }

    @Test
    public void aCommonTableExpressionOfTheViewsNameIsNoReadOfTheView() {
        engine.execute("CREATE OR REPLACE VIEW sv AS WITH sv AS (SELECT a + 10 AS a FROM u) SELECT a FROM sv");
        assertEquals(List.of("11", "12"), column("SELECT a FROM sv ORDER BY a"));
    }

    @Test
    public void aViewOfTheNameInAnotherSchemaIsReadAsAnyRelation() {
        engine.execute("CREATE SCHEMA other_s");
        engine.execute("USE SCHEMA test_schema");
        engine.execute("CREATE VIEW other_s.sv AS SELECT a + 100 AS a FROM test_schema.u");
        engine.execute("CREATE OR REPLACE VIEW sv AS SELECT a FROM other_s.sv");
        assertEquals(List.of("101", "102"), column("SELECT a FROM sv ORDER BY a"));
    }
}
