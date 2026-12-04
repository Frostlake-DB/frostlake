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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * GET_DDL of an external table (live-verified): {@code create or replace external table}, the declared columns -
 * VALUE is none of them - then the partition columns in the table's order, the location by the stage's name and the
 * path closed by a slash, REFRESH_ON_CREATE and AUTO_REFRESH where written FALSE, PATTERN, the file format - a named
 * one as written, a list by its TYPE as written and the options that differ from the type's defaults - and the
 * COMMENT, one line each. The third argument names the table and the stage in full, and a schema's or a database's
 * DDL holds no external table.
 */
public class ExternalTableGetDdlTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void stage() {
        engine.execute("CREATE OR REPLACE STAGE st URL='s3://snowflake-workshop-lab/'");
        engine.execute("CREATE OR REPLACE FILE FORMAT myff TYPE=CSV");
    }

    @Test
    public void columnsPartitionsAndOptions() {
        engine.execute("CREATE EXTERNAL TABLE d1 (a VARCHAR AS (value:c1::varchar) COMMENT 'cc', b NUMBER(10,2) NOT"
            + " NULL AS (value:c2::number(10,2)), c VARCHAR AS (metadata$filename)) PARTITION BY (c) LOCATION=@st/sub/dir"
            + " REFRESH_ON_CREATE=false AUTO_REFRESH=false PATTERN='.*[.]csv' FILE_FORMAT=(SKIP_HEADER=1 TYPE=csv"
            + " FIELD_DELIMITER='|') COMMENT='tc'");
        final String body = "( | \tA VARCHAR(16777216) AS (CAST(GET(VALUE, 'c1') AS VARCHAR)) COMMENT 'cc', |"
            + " \tB NUMBER(10,2) AS (TO_NUMBER(GET(VALUE, 'c2'), 10, 2)) NOT NULL, | \tC VARCHAR(16777216) AS"
            + " (METADATA$FILENAME)) | partition by (C) | location=@";
        final String tail = "/sub/dir/ | refresh_on_create=false | auto_refresh=false | pattern='.*[.]csv' |"
            + " file_format=(TYPE=csv FIELD_DELIMITER='|' SKIP_HEADER=1) | COMMENT='tc' | ;";
        assertCells(new String[][] {
            {"SELECT GET_DDL('table', 'd1')", "create or replace external table D1" + body + "ST" + tail},
            {"SELECT GET_DDL('table', 'd1', true)", "create or replace external table TEST_DB.TEST_SCHEMA.D1" + body
                + "TEST_DB.TEST_SCHEMA.ST" + tail},
        });
    }

    @Test
    public void partitionColumnsInTheTablesOrderAndDefaultsLeftOut() {
        engine.execute("CREATE EXTERNAL TABLE d1 (a VARCHAR NOT NULL AS (value:c1::varchar) COMMENT 'cc', b varchar"
            + " as (metadata$filename), c varchar as (metadata$filename)) PARTITION BY (c,B) LOCATION=@st/"
            + " REFRESH_ON_CREATE=true AUTO_REFRESH=true FILE_FORMAT=(type=csv skip_header=01 compression=gzip"
            + " null_if=('a','b') FIELD_OPTIONALLY_ENCLOSED_BY='\"' EMPTY_FIELD_AS_NULL=true) PATTERN='x'");
        assertAnswer("create or replace external table D1( | \tA VARCHAR(16777216) AS (CAST(GET(VALUE, 'c1') AS"
            + " VARCHAR)) NOT NULL COMMENT 'cc', | \tB VARCHAR(16777216) AS (METADATA$FILENAME), | \tC VARCHAR(16777216)"
            + " AS (METADATA$FILENAME)) | partition by (B, C) | location=@ST/ | pattern='x' | file_format=(TYPE=csv"
            + " SKIP_HEADER=1 FIELD_OPTIONALLY_ENCLOSED_BY='\\\"' NULL_IF=('a', 'b') COMPRESSION=gzip) | ;",
            "SELECT GET_DDL('table', 'd1')");
    }

    @Test
    public void formatsAndSwitches() {
        engine.execute("CREATE EXTERNAL TABLE d2 LOCATION=@st/a//b AUTO_REFRESH=true REFRESH_ON_CREATE=false"
            + " FILE_FORMAT=(STRIP_OUTER_ARRAY=TRUE type='json' COMPRESSION=GZIP)");
        engine.execute("CREATE EXTERNAL TABLE d3 LOCATION=@st AUTO_REFRESH=false FILE_FORMAT=(TYPE=PARQUET)");
        engine.execute("CREATE EXTERNAL TABLE d4 LOCATION=@st REFRESH_ON_CREATE=false AUTO_REFRESH=false"
            + " FILE_FORMAT=(FORMAT_NAME='myff')");
        engine.execute("CREATE EXTERNAL TABLE d5 LOCATION=@st REFRESH_ON_CREATE=false FILE_FORMAT=(TYPE=CSV"
            + " FORMAT_NAME='myff')");
        engine.execute("CREATE EXTERNAL TABLE d6 LOCATION=@test_schema.st/x/ REFRESH_ON_CREATE=false"
            + " FILE_FORMAT=(FORMAT_NAME=TEST_SCHEMA.myff)");
        engine.execute("CREATE EXTERNAL TABLE d7 LOCATION=@st REFRESH_ON_CREATE=false FILE_FORMAT=(TYPE=CSV NULL_IF=())");
        engine.execute("CREATE EXTERNAL TABLE d8 LOCATION=@st REFRESH_ON_CREATE=false FILE_FORMAT=(TYPE=CSV,"
            + " FIELD_DELIMITER=',') COMMENT='it''s'");
        engine.execute("CREATE EXTERNAL TABLE d9 LOCATION=@st AUTO_REFRESH=false REFRESH_ON_CREATE=false"
            + " FILE_FORMAT=(TYPE=PARQUET NULL_IF=('x'))");
        assertCells(new String[][] {
            {"SELECT GET_DDL('table', 'd2')", "create or replace external table D2 | location=@ST/a//b/ |"
                + " refresh_on_create=false | file_format=(TYPE=json NULL_IF=() COMPRESSION=GZIP STRIP_OUTER_ARRAY=TRUE)"
                + " | ;"},
            {"SELECT GET_DDL('table', 'd3')", "create or replace external table D3 | location=@ST/ |"
                + " auto_refresh=false | file_format=(TYPE=PARQUET NULL_IF=()) | ;"},
            {"SELECT GET_DDL('table', 'd4', true)", "create or replace external table TEST_DB.TEST_SCHEMA.D4 |"
                + " location=@TEST_DB.TEST_SCHEMA.ST/ | refresh_on_create=false | auto_refresh=false |"
                + " file_format=myff | ;"},
            {"SELECT GET_DDL('table', 'd5')", "create or replace external table D5 | location=@ST/ |"
                + " refresh_on_create=false | file_format=myff | ;"},
            {"SELECT GET_DDL('table', 'd6')", "create or replace external table D6 | location=@ST/x/ |"
                + " refresh_on_create=false | file_format=TEST_SCHEMA.myff | ;"},
            {"SELECT GET_DDL('table', 'd7')", "create or replace external table D7 | location=@ST/ |"
                + " refresh_on_create=false | file_format=(TYPE=CSV NULL_IF=()) | ;"},
            {"SELECT GET_DDL('table', 'd8')", "create or replace external table D8 | location=@ST/ |"
                + " refresh_on_create=false | file_format=(TYPE=CSV) | COMMENT='it''s' | ;"},
            {"SELECT GET_DDL('table', 'd9')", "create or replace external table D9 | location=@ST/ |"
                + " refresh_on_create=false | auto_refresh=false | file_format=(TYPE=PARQUET NULL_IF=('x')) | ;"},
        });
    }

    @Test
    public void aSchemasDdlHoldsNoExternalTable() {
        engine.execute("CREATE EXTERNAL TABLE d1 LOCATION=@st REFRESH_ON_CREATE=false FILE_FORMAT=(TYPE=CSV)");
        assertCells(new String[][] {
            {"SELECT GET_DDL('schema', 'test_schema')",
                "create or replace schema TEST_SCHEMA; |  | CREATE OR REPLACE FILE FORMAT MYFF | ;"},
            {"SELECT GET_DDL('external_table', 'd1')",
                "REFUSED SQL compilation error: | Invalid object type: 'EXTERNAL_TABLE'"},
        });
    }
}
