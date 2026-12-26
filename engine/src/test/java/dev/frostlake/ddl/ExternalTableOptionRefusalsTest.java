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
 * What CREATE EXTERNAL TABLE refuses among its options, in the order it does: the names and the values of the
 * FILE_FORMAT list before the format it names, and that before the list's TYPE and what the TYPE takes; the partition
 * columns a table needs and those it may not compute; COPY GRANTS with nothing replaced. And what DESCRIBE EXTERNAL
 * TABLE tells of a partition column, of the file format and of the location.
 */
public class ExternalTableOptionRefusalsTest extends MeasuredCellsTestSupport {

    private static final String ERROR = "REFUSED SQL compilation error: | ";

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "creates external tables over an external stage");
        engine.execute("CREATE OR REPLACE STAGE eto_st URL = 's3://bucket/path/'");
        engine.execute("CREATE OR REPLACE FILE FORMAT eto_json TYPE = JSON");
    }

    private void assertFormat(final String expected, final String list) {
        assertAnswer(expected, "CREATE EXTERNAL TABLE eto_t LOCATION = @eto_st REFRESH_ON_CREATE = false "
            + "FILE_FORMAT = (" + list + ")");
    }

    @Test
    public void theFileFormatListIsJudgedByNameValueNamedFormatAndType() {
        assertFormat(ERROR + "invalid parameter 'FOO'", "TYPE = CSV FOO = 1");
        assertFormat(ERROR + "invalid parameter 'FOO'", "FOO = 1 TYPE = XML");
        assertFormat(ERROR + "invalid parameter 'FOO'", "FORMAT_NAME = 'nope' FOO = 1");
        assertFormat(ERROR + "invalid parameter 'COMMENT'", "TYPE = CSV COMMENT = 'x'");
        assertFormat(ERROR + "invalid value ['x'] for parameter 'SKIP_HEADER'", "TYPE = CSV SKIP_HEADER = 'x'");
        assertFormat(ERROR + "Option SKIP_HEADER is not valid for file format type JSON.",
            "TYPE = JSON SKIP_HEADER = 1");
        assertFormat(ERROR + "Option SKIP_HEADER is not valid for file format type JSON.",
            "FORMAT_NAME = 'eto_json' SKIP_HEADER = 1");
        assertFormat(ERROR + "Option ENABLE_OCTAL is not valid for file format type CSV.",
            "TYPE = CSV FORMAT_NAME = 'eto_json'");
        assertFormat(ERROR + "invalid value [XML] for parameter 'TYPE'", "TYPE = XML");
    }

    @Test
    public void aParameterGivenTwiceAndACodecOfAnotherTypeAreTaken() {
        assertFormat("Table ETO_T successfully created.", "TYPE = CSV TYPE = CSV");
        engine.execute("DROP EXTERNAL TABLE eto_t");
        assertFormat("Table ETO_T successfully created.", "TYPE = CSV COMPRESSION = SNAPPY");
    }

    @Test
    public void aMissingFormatIsNamedBeforeAMissingTag() {
        assertAnswer(ERROR + "File format 'NOPE' does not exist or not authorized. Your primary role <ROLE> must have "
                + "at least one privilege granted on FILE FORMAT NOPE.",
            "CREATE EXTERNAL TABLE eto_t (a INT AS (1)) LOCATION = @eto_st REFRESH_ON_CREATE = false FILE_FORMAT = "
                + "(FORMAT_NAME = 'nope') WITH TAG (eto_missing = 'x')");
    }

    @Test
    public void theTablesOwnTagsAreKept() {
        engine.execute("CREATE OR REPLACE TAG eto_tag");
        engine.execute("CREATE EXTERNAL TABLE eto_t LOCATION = @eto_st REFRESH_ON_CREATE = false FILE_FORMAT = "
            + "(TYPE = CSV) WITH TAG (eto_tag = 'kept')");
        assertEngineAnswer("kept", "SELECT SYSTEM$GET_TAG('eto_tag', 'eto_t', 'TABLE')");
    }

    @Test
    public void partitionColumns() {
        final String tail = " LOCATION = @eto_st REFRESH_ON_CREATE = false FILE_FORMAT = (TYPE = CSV)";
        assertAnswer(ERROR + "Function GET is not supported in an external table partition column expression.",
            "CREATE EXTERNAL TABLE eto_t (a VARCHAR AS (value:c1::varchar)) PARTITION BY (a)" + tail);
        assertAnswer("REFUSED SQL compilation error: External table with user-specified partitions must contain "
                + "partition columns.",
            "CREATE EXTERNAL TABLE eto_t (a VARCHAR AS (value:c1::varchar)) PARTITION_TYPE = USER_SPECIFIED" + tail);
        // A column that partitions by the values its user adds reads them from the partition's own metadata.
        assertEngineAnswer("Table ETO_T successfully created.",
            "CREATE EXTERNAL TABLE eto_t (a DATE AS (PARSE_JSON(metadata$external_table_partition):A::DATE)) "
                + "PARTITION BY (a) PARTITION_TYPE = USER_SPECIFIED" + tail);
    }

    @Test
    public void copyGrantsNeedsATableItReplaces() {
        final String tail = " EXTERNAL TABLE eto_t LOCATION = @eto_st REFRESH_ON_CREATE = false FILE_FORMAT = "
            + "(TYPE = CSV) COPY GRANTS";
        assertAnswer(ERROR + "Invalid operation COPY GRANTS without specifying source object.", "CREATE" + tail);
        assertEngineAnswer("Table ETO_T successfully created.", "CREATE OR REPLACE" + tail);
    }

    @Test
    public void aPartitionColumnIsDescribedAsOneAndItsConversionAsACast() {
        engine.execute("CREATE EXTERNAL TABLE eto_t (d DATE AS TO_DATE(metadata$filename), f VARCHAR AS "
            + "(metadata$filename)) PARTITION BY (d) LOCATION = @eto_st REFRESH_ON_CREATE = false FILE_FORMAT = "
            + "(TYPE = CSV)");
        assertAnswer("VALUE|VARIANT|COLUMN|Y|null|N|N|null|null|The value of this row|null|null|null ;; "
                + "D|DATE|PARTITION|Y|null|N|N|null|CAST(METADATA$FILENAME AS DATE)|null|null|null|null ;; "
                + "F|VARCHAR(16777216)|VIRTUAL|Y|null|N|N|null|METADATA$FILENAME|null|null|null|null",
            "DESC EXTERNAL TABLE eto_t");
    }

    @Test
    public void theStagePropertiesAreTheTablesFormatAndLocation() {
        engine.execute("CREATE EXTERNAL TABLE eto_t LOCATION = @eto_st/sub REFRESH_ON_CREATE = false FILE_FORMAT = "
            + "(TYPE = CSV SKIP_HEADER = 1)");
        engine.execute("DESC EXTERNAL TABLE eto_t TYPE = STAGE");
        assertAnswer("ON_ERROR|CONTINUE|ABORT_STATEMENT ;; SKIP_HEADER|1|0 ;; URL|[s3://bucket/path/sub/]|",
            "SELECT \"property\", \"property_value\", \"property_default\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) "
                + "WHERE \"property\" IN ('ON_ERROR', 'URL', 'SKIP_HEADER') ORDER BY \"parent_property\", "
                + "\"property\" DESC");
    }

    @Test
    public void getDdlKnowsNoExternalTableType() {
        assertAnswer(ERROR + "Invalid object type: 'EXTERNAL_TABLE'", "SELECT GET_DDL('external_table', 'eto_t')");
    }
}
