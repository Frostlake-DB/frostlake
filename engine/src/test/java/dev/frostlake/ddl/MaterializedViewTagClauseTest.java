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

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * The TAG clause of CREATE MATERIALIZED VIEW (documented) sets the view's tags as a view's clause sets its own: each
 * tag has to be there, a tag takes one value, and the tags read back from the view.
 */
public class MaterializedViewTagClauseTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE mvt_t (a INT)");
        engine.execute("INSERT INTO mvt_t VALUES (1)");
        engine.execute("CREATE TAG mvt_cost");
        engine.execute("CREATE TAG mvt_team");
    }

    @Test
    public void theClauseSetsTheViewsTags() {
        assertAnswer("Materialized view MVT_V successfully created.", "CREATE MATERIALIZED VIEW mvt_v WITH TAG "
            + "(mvt_cost = 'low', mvt_team = 'data') AS SELECT a FROM mvt_t");
        assertAnswer("low|data", "SELECT SYSTEM$GET_TAG('mvt_cost', 'mvt_v', 'TABLE'), "
            + "SYSTEM$GET_TAG('mvt_team', 'mvt_v', 'TABLE')");
        assertAnswer("MVT_COST|low|MVT_V ;; MVT_TEAM|data|MVT_V", "SELECT tag_name, tag_value, object_name FROM "
            + "TABLE(information_schema.tag_references('mvt_v', 'TABLE')) ORDER BY tag_name");
        // Without WITH, and a replacement's clause in place of the replaced view's.
        assertAnswer("Materialized view MVT_V successfully created.", "CREATE OR REPLACE MATERIALIZED VIEW mvt_v TAG "
            + "(mvt_team = 'ops') AS SELECT a FROM mvt_t");
        assertAnswer("null|ops", "SELECT SYSTEM$GET_TAG('mvt_cost', 'mvt_v', 'TABLE'), "
            + "SYSTEM$GET_TAG('mvt_team', 'mvt_v', 'TABLE')");
        assertAnswer("1", "SELECT a FROM mvt_v");
    }

    @Test
    public void aTagTakesOneValueAndHasToBeThere() {
        assertAnswer("REFUSED Same tag MVT_COST with multiple values provided, values = low, high",
            "CREATE MATERIALIZED VIEW mvt_two WITH TAG (mvt_cost = 'low', mvt_cost = 'high') AS SELECT a FROM mvt_t");
        assertAnswer("REFUSED SQL compilation error: | Tag 'TEST_DB.TEST_SCHEMA.MVT_NONE' does not exist or not "
                + "authorized. Your primary role <ROLE> must have at least one privilege granted on TAG "
                + "TEST_DB.TEST_SCHEMA.MVT_NONE.",
            "CREATE MATERIALIZED VIEW mvt_two WITH TAG (mvt_none = 'x') AS SELECT a FROM mvt_t");
        assertAnswer("REFUSED SQL compilation error: | Object 'MVT_TWO' does not exist or not authorized. Your primary "
                + "role <ROLE> must have at least one privilege granted on TABLE MVT_TWO.", "SELECT * FROM mvt_two");
        // The same value twice is one value.
        assertAnswer("Materialized view MVT_TWO successfully created.",
            "CREATE MATERIALIZED VIEW mvt_two WITH TAG (mvt_cost = 'low', mvt_cost = 'low') AS SELECT a FROM mvt_t");
        assertAnswer("low", "SELECT SYSTEM$GET_TAG('mvt_cost', 'mvt_two', 'TABLE')");
    }
}
