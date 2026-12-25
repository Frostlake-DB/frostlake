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
package dev.frostlake.ddl;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CREATE OR ALTER SEMANTIC VIEW, as documented: it makes the view, or brings the one that is there to the written
 * definition - what the statement leaves out, the comment included, is gone - and keeps the view's privileges, its
 * tags and the moment it was created. No account ran these statements: every answer is the engine's own.
 */
public class CreateOrAlterSemanticViewTest extends MeasuredCellsTestSupport {

    private static final String OK = "Statement executed successfully.";
    private static final String CREATED = "Semantic view OASV successfully created.";
    private static final String TABLES = " SEMANTIC VIEW oasv TABLES (oasv_t PRIMARY KEY (a))";

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the statements here are held to the documentation alone");
    }

    @Override
    protected void setupTest() {
        if (!isLiveSnowflake()) {
            engine.execute("CREATE TABLE oasv_t (a INT, b INT)");
        }
    }

    private Object createdOn() {
        return engine.executeQuery("SHOW SEMANTIC VIEWS LIKE 'OASV' ->> SELECT \"created_on\"::VARCHAR FROM $1").getRows()
            .get(0).getValue(0);
    }

    @Test
    public void itMakesTheViewThenAltersIt() {
        assertEngineAnswer(CREATED, "CREATE OR ALTER" + TABLES + " METRICS (oasv_t.m AS SUM(oasv_t.b)) COMMENT = 'one'");
        engine.execute("CREATE ROLE oasv_role");
        engine.execute("GRANT SELECT ON SEMANTIC VIEW oasv TO ROLE oasv_role");
        engine.execute("CREATE TAG oasv_tag");
        engine.execute("ALTER SEMANTIC VIEW oasv SET TAG oasv_tag = 'kept'");
        final Object created = createdOn();
        assertEngineAnswer(OK, "CREATE OR ALTER" + TABLES + " DIMENSIONS (oasv_t.a AS oasv_t.a)"
            + " METRICS (oasv_t.m AS MAX(oasv_t.b))");
        assertEngineAnswer("create or replace semantic view OASV | \ttables ( | \t\tTEST_DB.TEST_SCHEMA.OASV_T primary key"
            + " (A) | \t) | \tdimensions ( | \t\tOASV_T.A as oasv_t.a | \t) | \tmetrics ( | \t\tOASV_T.M as MAX(oasv_t.b)"
            + " | \t);", "SELECT GET_DDL('SEMANTIC_VIEW', 'oasv')");
        assertEngineAnswer("null", "SHOW SEMANTIC VIEWS LIKE 'OASV' ->> SELECT \"comment\" FROM $1");
        assertEngineAnswer("SELECT", "SHOW GRANTS TO ROLE oasv_role ->> SELECT \"privilege\" FROM $1");
        assertTrue(engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getSemanticViewExact("OASV")
            .getTagValues().containsValue("kept"));
        assertEquals(created, createdOn());
        // OR REPLACE makes a view of its own, with none of them.
        assertEngineAnswer(CREATED, "CREATE OR REPLACE" + TABLES + " METRICS (oasv_t.m AS MAX(oasv_t.b))");
        assertEngineAnswer("", "SHOW GRANTS TO ROLE oasv_role ->> SELECT \"privilege\" FROM $1");
        engine.execute("DROP ROLE oasv_role");
    }

    @Test
    public void aRefusedDefinitionChangesNothing() {
        engine.execute("CREATE OR ALTER" + TABLES + " METRICS (oasv_t.m AS SUM(oasv_t.b)) COMMENT = 'one'");
        assertRefusedHolding("NOSUCH", "CREATE OR ALTER" + TABLES + " METRICS (oasv_t.m AS SUM(oasv_t.nosuch))");
        assertEngineAnswer("one", "SHOW SEMANTIC VIEWS LIKE 'OASV' ->> SELECT \"comment\" FROM $1");
        engine.execute("CREATE VIEW oasv_v AS SELECT 1 AS a");
        assertEngineAnswer("REFUSED SQL compilation error: | Object 'OASV_V' already exists as VIEW", "CREATE OR ALTER"
            + " SEMANTIC VIEW oasv_v TABLES (oasv_t PRIMARY KEY (a)) METRICS (oasv_t.m AS SUM(oasv_t.b))");
    }

    @Test
    public void whatItDoesNotRead() {
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected 'IF'.",
            "CREATE OR ALTER SEMANTIC VIEW IF NOT EXISTS oasv TABLES (oasv_t PRIMARY KEY (a)) METRICS (oasv_t.m AS"
                + " SUM(oasv_t.b))");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 2 at position 0 unexpected 'COPY'.",
            "CREATE OR ALTER" + TABLES + " METRICS (oasv_t.m AS SUM(oasv_t.b))\nCOPY GRANTS");
    }
}
