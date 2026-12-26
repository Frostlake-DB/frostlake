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

import static org.junit.jupiter.api.Assumptions.assumeFalse;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CREATE CORTEX SEARCH SERVICE takes a PRIMARY KEY straight after the search column, its list bracketed or not, and
 * the properties REFRESH_MODE, INITIALIZE and INHERIT_DATA_GOVERNANCE_POLICIES beside WAREHOUSE and TARGET_LAG. The
 * governance flag takes TRUE, FALSE or NULL, any other value being invalid; a property named twice is a duplicate,
 * and a name that is no property of a service is invalid (all live-verified on the statement's checks; the listing
 * reads back what was set).
 */
public class CortexSearchServiceCreatePropertiesTest extends MeasuredCellsTestSupport {

    private static final String HEAD = "CREATE CORTEX SEARCH SERVICE s1 ON txt";
    private static final String NEEDED = " WAREHOUSE = COMPUTE_WH TARGET_LAG = '1 day'";
    private static final String QUERY = " AS SELECT id, txt, cat FROM docs";

    @BeforeEach
    public void source() {
        engine.execute("CREATE OR REPLACE TABLE docs (id INT, txt VARCHAR, cat VARCHAR)");
    }

    @Test
    public void thePropertiesAreJudged() {
        assertCells(new String[][] {
            {HEAD + NEEDED + " INHERIT_DATA_GOVERNANCE_POLICIES = 'TRUE'" + QUERY,
                "REFUSED SQL compilation error: | invalid value ['TRUE'] for parameter 'INHERIT_DATA_GOVERNANCE_POLICIES'"},
            {HEAD + NEEDED + " INHERIT_DATA_GOVERNANCE_POLICIES = 1" + QUERY,
                "REFUSED SQL compilation error: | invalid value [1] for parameter 'INHERIT_DATA_GOVERNANCE_POLICIES'"},
            {HEAD + NEEDED + " NOSUCH_PROP = TRUE" + QUERY,
                "REFUSED SQL compilation error: | invalid property 'NOSUCH_PROP' for 'CORTEX_SEARCH_SERVICE'"},
            {HEAD + NEEDED + " INHERIT_DATA_GOVERNANCE_POLICIES = TRUE INHERIT_DATA_GOVERNANCE_POLICIES = FALSE" + QUERY,
                "REFUSED SQL compilation error: | duplicate property 'INHERIT_DATA_GOVERNANCE_POLICIES';"},
            {HEAD + " WAREHOUSE = COMPUTE_WH WAREHOUSE = COMPUTE_WH TARGET_LAG = '1 day'" + QUERY,
                "REFUSED SQL compilation error: | duplicate property 'WAREHOUSE';"},
            {HEAD + NEEDED + " INHERIT_DATA_GOVERNANCE_POLICIES TRUE" + QUERY,
                "REFUSED SQL compilation error: | syntax error line 1 at position 116 unexpected 'TRUE'."},
            {HEAD + " PRIMARY KEY ()" + NEEDED + QUERY,
                "REFUSED SQL compilation error: | syntax error line 1 at position 52 unexpected ')'."},
        });
    }

    @Test
    public void aServiceKeepsWhatItWasCreatedWith() {
        // A trial account cannot build a service ("AI function EMBED_TEXT_768 is not available for trial accounts.").
        assumeFalse(isLiveSnowflake(), "the account builds no search service");
        engine.execute(HEAD + " PRIMARY KEY (id) ATTRIBUTES cat" + NEEDED + " REFRESH_MODE = 'INCREMENTAL'"
            + " INITIALIZE = 'ON_SCHEDULE' INHERIT_DATA_GOVERNANCE_POLICIES = TRUE" + QUERY);
        engine.execute("CREATE CORTEX SEARCH SERVICE s2 ON txt PRIMARY KEY id" + NEEDED + QUERY);
        assertAnswer("S1|[\"ID\"]|INCREMENTAL|true ;; S2|[\"ID\"]|AUTO|false",
            "SHOW CORTEX SEARCH SERVICES ->> SELECT \"name\", \"primary_key_columns\", \"refresh_mode\","
                + " \"inherit_data_governance_policies\" FROM $1 ORDER BY 1");
    }
}
