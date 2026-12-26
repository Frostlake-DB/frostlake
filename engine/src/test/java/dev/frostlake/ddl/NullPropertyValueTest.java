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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * NULL given to a property of a schema or a stage: some take it and are left unset, the others refuse it each in its
 * own words. And a stage's AWS_KEY_ID, which DESCRIBE STAGE tells.
 */
public class NullPropertyValueTest extends MeasuredCellsTestSupport {

    private static final String ERROR = "REFUSED SQL compilation error: | ";
    private static final String NO_LIST = ERROR + "invalid value [Not a property list: NULL] for parameter '{1}'";
    private static final String NO_DIRECTORY = "REFUSED Parameter for directory requires property list. Example: "
        + "DIRECTORY=(ENABLE=TRUE AUTO_REFRESH=FALSE).";

    @Test
    public void aSchemaIsLeftWithoutTheProperty() {
        assertAnswer("Schema NPV_S successfully created.",
            "CREATE OR REPLACE SCHEMA npv_s COMMENT = NULL DATA_RETENTION_TIME_IN_DAYS = NULL");
        assertAnswer("Schema NPV_S successfully created.",
            "CREATE OR REPLACE SCHEMA npv_s DEFAULT_DDL_COLLATION = NULL");
        assertEngineAnswer(ERROR + "invalid value [NULL] for parameter 'MAX_DATA_EXTENSION_TIME_IN_DAYS'",
            "CREATE OR REPLACE SCHEMA npv_s MAX_DATA_EXTENSION_TIME_IN_DAYS = NULL");
        engine.execute("DROP SCHEMA IF EXISTS npv_s");
        engine.execute("USE SCHEMA test_db.test_schema");
    }

    @Test
    public void aStageJudgesNullByTheProperty() {
        assertAnswer("Stage area NPV_A successfully created.", "CREATE STAGE npv_a COPY_OPTIONS = NULL");
        assertAnswer(ERROR + "invalid value 'null' for property 'USE_PRIVATELINK_ENDPOINT'",
            "CREATE STAGE npv_t URL = 's3://bucket/' USE_PRIVATELINK_ENDPOINT = NULL");
        assertAnswer(ERROR + "invalid property 'FOO' for 'STAGE'", "CREATE STAGE npv_t FOO = NULL");
        assertAnswer(ERROR + "invalid property 'AWS_ROLE' for 'STAGE'", "CREATE STAGE npv_t AWS_ROLE = NULL");
        assertAnswer(ERROR + "invalid value [NULL] for parameter 'URL'", "CREATE STAGE npv_t URL = NULL");
        assertAnswer(NO_DIRECTORY, "CREATE STAGE npv_t DIRECTORY = NULL");
        assertAnswer(ERROR + "File format 'NULL' does not exist or not authorized. Your primary role <ROLE> must have "
            + "at least one privilege granted on FILE FORMAT NULL.", "CREATE STAGE npv_t FILE_FORMAT = NULL");
        assertAnswer(NO_LIST, "CREATE STAGE npv_t URL = 's3://bucket/' CREDENTIALS = NULL");
        assertAnswer(NO_LIST, "CREATE STAGE npv_t URL = 's3://bucket/' ENCRYPTION = NULL");
        assertEngineAnswer(ERROR + "invalid value [NULL] for parameter 'ENDPOINT'",
            "CREATE STAGE npv_t URL = 's3://bucket/' ENDPOINT = NULL");
        assertEngineAnswer(ERROR + "invalid value [NULL] for parameter 'STORAGE_INTEGRATION'",
            "CREATE STAGE npv_t URL = 's3://bucket/' STORAGE_INTEGRATION = NULL");
    }

    @Test
    public void anAlterJudgesThemAlike() {
        Assumptions.assumeFalse(isLiveSnowflake(), "creates an external stage");
        engine.execute("CREATE STAGE npv_x URL = 's3://bucket/'");
        assertAnswer(ERROR + "invalid property 'FOO' for 'STAGE'", "ALTER STAGE npv_x SET FOO = NULL");
        assertAnswer(NO_DIRECTORY, "ALTER STAGE npv_x SET DIRECTORY = NULL");
        assertAnswer(ERROR + "invalid value 'null' for property 'USE_PRIVATELINK_ENDPOINT'",
            "ALTER STAGE npv_x SET USE_PRIVATELINK_ENDPOINT = NULL");
        assertEngineAnswer(ERROR + "invalid value [NULL] for parameter 'URL'", "ALTER STAGE npv_x SET URL = NULL");
        assertEngineAnswer(NO_LIST, "ALTER STAGE npv_x SET CREDENTIALS = NULL");
    }

    @Test
    public void aListIsNoSwitch() {
        assertAnswer("REFUSED Invalid value specified for property 'USE_PRIVATELINK_ENDPOINT'",
            "CREATE STAGE npv_t URL = 's3://bucket/' USE_PRIVATELINK_ENDPOINT = (TRUE)");
        assertEngineAnswer(ERROR + "invalid value [Not a property list: TOK_CONSTANT_LIST] for parameter '{1}'",
            "CREATE STAGE npv_t URL = 's3://bucket/' CREDENTIALS = (TRUE)");
    }

    @Test
    public void anS3StageTellsTheKeyItSignsWith() {
        Assumptions.assumeFalse(isLiveSnowflake(), "creates external stages");
        engine.execute("CREATE STAGE npv_k URL = 's3://bucket/a/' CREDENTIALS = (AWS_KEY_ID = 'a' "
            + "AWS_SECRET_KEY = 'b')");
        assertKey("a", "npv_k");
        engine.execute("ALTER STAGE npv_k SET CREDENTIALS = (AWS_KEY_ID = 'z' AWS_SECRET_KEY = 'b')");
        assertKey("z", "npv_k");
        engine.execute("CREATE STAGE npv_n URL = 's3://bucket/'");
        assertKey("", "npv_n");
        engine.execute("CREATE STAGE npv_i");
        engine.execute("DESC STAGE npv_i");
        assertAnswer("0", "SELECT COUNT(*) FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) WHERE \"parent_property\" = "
            + "'STAGE_CREDENTIALS'");
    }

    private void assertKey(final String key, final String stage) {
        engine.execute("DESC STAGE " + stage);
        assertAnswer("STAGE_CREDENTIALS|AWS_KEY_ID|String|" + key + "|",
            "SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) WHERE \"parent_property\" = 'STAGE_CREDENTIALS'");
    }
}
