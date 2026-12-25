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

/**
 * CREATE [OR REPLACE] [SECURE] INTERACTIVE MATERIALIZED VIEW, as documented: a materialized view over one interactive
 * table, of either kind, which no standard materialized view reads and which is itself no source of a dynamic table.
 * No account ran these statements: every answer is the engine's own, held to the documentation.
 */
public class InteractiveMaterializedViewTest extends MeasuredCellsTestSupport {

    private static final String REFUSED = "REFUSED SQL compilation error: | ";
    private static final String BY_REGION = "AS SELECT region, SUM(amount) AS total FROM imv_orders GROUP BY region";

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the statements here are held to the documentation alone");
    }

    @Override
    protected void setupTest() {
        if (isLiveSnowflake()) {
            return;
        }
        engine.execute("CREATE TABLE imv_source (id INT, region VARCHAR, amount INT)");
        engine.execute("INSERT INTO imv_source VALUES (1, 'eu', 10), (2, 'us', 20), (3, 'eu', 5)");
        engine.execute("CREATE INTERACTIVE TABLE imv_orders CLUSTER BY (id) AS SELECT * FROM imv_source");
    }

    @Test
    public void itIsMadeOverAnInteractiveTable() {
        assertEngineAnswer("Materialized view IMV successfully created.",
            "CREATE INTERACTIVE MATERIALIZED VIEW IF NOT EXISTS imv " + BY_REGION);
        assertEngineAnswer("eu|15 ;; us|20", "SELECT * FROM imv ORDER BY region");
        assertEngineAnswer("IMV already exists, statement succeeded.",
            "CREATE INTERACTIVE MATERIALIZED VIEW IF NOT EXISTS imv " + BY_REGION);
        engine.execute("INSERT OVERWRITE INTO imv_orders SELECT * FROM imv_source WHERE id = 1");
        assertEngineAnswer("eu|10", "SELECT * FROM imv ORDER BY region");
        assertEngineAnswer("create or replace interactive materialized view IMV( | \tREGION, | \tTOTAL | ) as SELECT"
            + " region, SUM(amount) AS total FROM imv_orders GROUP BY region;", "SELECT GET_DDL('VIEW', 'imv')");
        assertEngineAnswer("Materialized view IMV successfully created.",
            "CREATE OR REPLACE SECURE INTERACTIVE MATERIALIZED VIEW imv " + BY_REGION);
        assertEngineAnswer("IMV|true", "SHOW MATERIALIZED VIEWS LIKE 'IMV' ->> SELECT \"name\", \"is_secure\" FROM $1");
    }

    @Test
    public void itIsMadeOverOneThatRefreshesItself() {
        engine.execute("CREATE INTERACTIVE TABLE imv_live CLUSTER BY (id) TARGET_LAG = '5 minutes' WAREHOUSE ="
            + " compute_wh AS SELECT * FROM imv_source");
        assertEngineAnswer("Materialized view IMV successfully created.", "CREATE INTERACTIVE MATERIALIZED VIEW imv AS"
            + " SELECT region, SUM(amount) AS total FROM imv_live GROUP BY region");
        assertEngineAnswer("eu|15 ;; us|20", "SELECT * FROM imv ORDER BY region");
        engine.execute("INSERT INTO imv_source VALUES (4, 'ap', 1)");
        engine.execute("ALTER INTERACTIVE TABLE imv_live REFRESH");
        assertEngineAnswer("ap|1 ;; eu|15 ;; us|20", "SELECT * FROM imv ORDER BY region");
    }

    @Test
    public void whichTableAMaterializedViewReads() {
        assertEngineAnswer(REFUSED + "Invalid operation CREATE INTERACTIVE MATERIALIZED VIEW on table 'IMV_SOURCE': it"
            + " is not an interactive table.", "CREATE INTERACTIVE MATERIALIZED VIEW imv AS SELECT id FROM imv_source");
        assertEngineAnswer(REFUSED + "Invalid operation CREATE MATERIALIZED VIEW on table 'IMV_ORDERS': it is an"
            + " interactive table.", "CREATE MATERIALIZED VIEW imv AS SELECT id FROM imv_orders");
        engine.execute("CREATE INTERACTIVE MATERIALIZED VIEW imv " + BY_REGION);
        assertEngineAnswer(REFUSED + "Invalid operation CREATE DYNAMIC TABLE on materialized view 'IMV': it is an"
            + " interactive materialized view.", "CREATE DYNAMIC TABLE imv_d TARGET_LAG = '5 minutes' WAREHOUSE ="
            + " compute_wh AS SELECT * FROM imv");
        assertRefusedHolding("More than one table referenced in the view definition", "CREATE MATERIALIZED VIEW imv_2 AS SELECT region FROM imv");
        assertRefusedHolding("Join types [INNER_JOIN] not allowed", "CREATE INTERACTIVE MATERIALIZED"
            + " VIEW imv_2 AS SELECT a.id FROM imv_orders a JOIN imv_orders b ON a.id = b.id");
    }

    @Test
    public void theWordStandsWhereTheDocumentationPutsIt() {
        assertRefusedHolding("unexpected 'INTERACTIVE'", "CREATE MATERIALIZED INTERACTIVE VIEW imv " + BY_REGION);
        assertRefusedHolding("unexpected 'INTERACTIVE'", "CREATE INTERACTIVE VIEW imv " + BY_REGION);
        assertRefusedHolding("syntax error line 1 at position", "DROP INTERACTIVE MATERIALIZED VIEW imv");
        assertEngineAnswer("Table INTERACTIVE successfully created.",
            "CREATE TABLE interactive (interactive INT, \"materialized\" INT)");
        assertEngineAnswer("Materialized view M successfully created.",
            "CREATE MATERIALIZED VIEW m AS SELECT interactive FROM interactive");
    }
}
