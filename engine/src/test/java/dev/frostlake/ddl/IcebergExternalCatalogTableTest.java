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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CREATE ICEBERG TABLE for a table an external catalog manages, as documented: written with no column list, it
 * names the table in AWS Glue or in an Iceberg REST catalog (CATALOG_TABLE_NAME), a metadata file of Iceberg files
 * in object storage (METADATA_FILE_PATH) or the location of Delta files (BASE_LOCATION). The engine records the
 * table and lists it; its columns, data and metadata live in the catalog outside, which the engine does not reach,
 * so every statement that would read or write its rows is refused in the engine's own words. No account ran these
 * statements: every answer is the engine's own, held to the documentation.
 */
public class IcebergExternalCatalogTableTest extends MeasuredCellsTestSupport {

    private static final String OK = "Statement executed successfully.";
    private static final String LISTED = "SHOW ICEBERG TABLES LIKE 'IX_%' ->> SELECT \"name\", \"external_volume_name\","
        + " \"catalog_name\", \"iceberg_table_type\", \"catalog_table_name\", \"catalog_namespace\", \"base_location\","
        + " \"can_write_metadata\", \"comment\" FROM $1 ORDER BY 1";

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the volume and the catalogs are invented here");
    }

    @Override
    protected void setupTest() {
        if (isLiveSnowflake()) {
            return;
        }
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("CREATE EXTERNAL VOLUME ix_vol STORAGE_LOCATIONS = ((NAME = 'one' STORAGE_PROVIDER = 'S3'"
            + " STORAGE_BASE_URL = 's3://bucket/iceberg/'"
            + " STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::123456789012:role/r'))");
        engine.execute("CREATE CATALOG INTEGRATION ix_glue CATALOG_SOURCE = GLUE CATALOG_NAMESPACE = 'lake'"
            + " TABLE_FORMAT = ICEBERG GLUE_AWS_ROLE_ARN = 'arn:aws:iam::123456789012:role/r'"
            + " GLUE_CATALOG_ID = '123456789012' GLUE_REGION = 'us-east-1' ENABLED = TRUE");
        engine.execute("CREATE CATALOG INTEGRATION ix_rest CATALOG_SOURCE = ICEBERG_REST TABLE_FORMAT = ICEBERG"
            + " CATALOG_NAMESPACE = 'restns' REST_CONFIG = (CATALOG_URI = 'https://catalog.example.com/api')"
            + " REST_AUTHENTICATION = (TYPE = BEARER BEARER_TOKEN = 'x') ENABLED = TRUE");
        engine.execute("CREATE CATALOG INTEGRATION ix_files CATALOG_SOURCE = OBJECT_STORE TABLE_FORMAT = ICEBERG"
            + " ENABLED = TRUE");
        engine.execute("CREATE CATALOG INTEGRATION ix_delta CATALOG_SOURCE = OBJECT_STORE TABLE_FORMAT = DELTA"
            + " ENABLED = TRUE");
    }

    @AfterEach
    public void dropWhatTheAccountHolds() {
        if (isLiveSnowflake()) {
            return;
        }
        for (final String statement : new String[] {"DROP ICEBERG TABLE IF EXISTS ix_glue_t",
            "DROP ICEBERG TABLE IF EXISTS ix_rest_t", "DROP ICEBERG TABLE IF EXISTS ix_files_t",
            "DROP ICEBERG TABLE IF EXISTS ix_delta_t", "DROP ICEBERG TABLE IF EXISTS ix_quoted",
            "DROP INTEGRATION IF EXISTS ix_glue", "DROP INTEGRATION IF EXISTS ix_rest",
            "DROP INTEGRATION IF EXISTS ix_files", "DROP INTEGRATION IF EXISTS ix_delta",
            "DROP EXTERNAL VOLUME IF EXISTS ix_vol"}) {
            engine.execute(statement);
        }
    }

    @Test
    public void theDocumentedFormsAreRecordedAndListed() {
        // A table of AWS Glue, named by its volume, its catalog integration and the catalog's table alone.
        assertEngineAnswer("Table IX_GLUE_T successfully created.", "CREATE OR REPLACE ICEBERG TABLE ix_glue_t"
            + " EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_glue' CATALOG_TABLE_NAME = 'glue_orders'");
        assertEngineAnswer("Table IX_REST_T successfully created.", "CREATE ICEBERG TABLE IF NOT EXISTS ix_rest_t"
            + " EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_rest' CATALOG_TABLE_NAME = 'remote' CATALOG_NAMESPACE = 'ns2'"
            + " AUTO_REFRESH = TRUE REPLACE_INVALID_CHARACTERS = TRUE COMMENT = 'a rest table'");
        assertEngineAnswer("Table IX_FILES_T successfully created.", "CREATE ICEBERG TABLE ix_files_t"
            + " EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_files'"
            + " METADATA_FILE_PATH = 'path/to/metadata/v1.metadata.json'");
        assertEngineAnswer("Table IX_DELTA_T successfully created.", "CREATE ICEBERG TABLE ix_delta_t"
            + " EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_delta' BASE_LOCATION = 'relative/path/'");
        // A table that names no namespace is in its catalog integration's; none is the catalog's that writes it.
        assertEngineAnswer("IX_DELTA_T|IX_VOL|IX_DELTA|UNMANAGED|null|null|relative/path/|Y| ;; "
            + "IX_FILES_T|IX_VOL|IX_FILES|UNMANAGED|null|null|null|Y| ;; "
            + "IX_GLUE_T|IX_VOL|IX_GLUE|UNMANAGED|glue_orders|lake|null|Y| ;; "
            + "IX_REST_T|IX_VOL|IX_REST|UNMANAGED|remote|ns2|null|Y|a rest table", LISTED);
        assertEngineAnswer("IX_DELTA_T|Y ;; IX_FILES_T|Y ;; IX_GLUE_T|Y ;; IX_REST_T|Y",
            "SHOW TABLES LIKE 'IX_%' ->> SELECT \"name\", \"is_iceberg\" FROM $1 ORDER BY 1");
        // The engine knows no column of it: the catalog outside defines them.
        assertEngineAnswer("", "DESCRIBE ICEBERG TABLE ix_glue_t");
        assertEngineAnswer("", "DESCRIBE TABLE ix_glue_t");
        assertEngineAnswer("", "SHOW COLUMNS IN TABLE ix_glue_t");
        // Its DDL is the statement that records it again.
        assertEngineAnswer("create or replace ICEBERG TABLE IX_REST_T |  EXTERNAL_VOLUME = 'IX_VOL' |  CATALOG ="
            + " 'IX_REST' |  CATALOG_TABLE_NAME = 'remote' |  CATALOG_NAMESPACE = 'ns2' |  COMMENT = 'a rest table';",
            "SELECT GET_DDL('TABLE', 'ix_rest_t')");
        assertEngineAnswer("create or replace ICEBERG TABLE IX_FILES_T |  EXTERNAL_VOLUME = 'IX_VOL' |  CATALOG ="
            + " 'IX_FILES' |  METADATA_FILE_PATH = 'path/to/metadata/v1.metadata.json';",
            "SELECT GET_DDL('ICEBERG_TABLE', 'ix_files_t')");
        // IF NOT EXISTS leaves the table that is there, and OR REPLACE makes it anew.
        assertEngineAnswer("IX_REST_T already exists, statement succeeded.", "CREATE ICEBERG TABLE IF NOT EXISTS"
            + " ix_rest_t EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_rest' CATALOG_TABLE_NAME = 'other'");
        assertEngineAnswer("Table IX_GLUE_T successfully created.", "CREATE OR REPLACE ICEBERG TABLE ix_glue_t"
            + " EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_glue' CATALOG_TABLE_NAME = 'renamed'"
            + " CATALOG_NAMESPACE = 'other'");
        assertEngineAnswer("renamed|other", "SHOW ICEBERG TABLES LIKE 'IX_GLUE_T' ->> SELECT \"catalog_table_name\","
            + " \"catalog_namespace\" FROM $1");
    }

    @Test
    public void readingOrWritingItsRowsIsRefused() {
        engine.execute("CREATE ICEBERG TABLE ix_glue_t EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_glue'"
            + " CATALOG_TABLE_NAME = 'glue_orders'");
        engine.execute("CREATE TABLE ix_plain (a INT)");
        engine.execute("INSERT INTO ix_plain VALUES (1)");
        final String refused = "REFUSED Unsupported feature 'reading Iceberg table IX_GLUE_T': the catalog integration"
            + " IX_GLUE manages its data and metadata outside, which Frostlake does not read.";
        assertEngineAnswer(refused, "SELECT COUNT(*) FROM ix_glue_t");
        assertEngineAnswer(refused, "SELECT * FROM test_db.test_schema.ix_glue_t LIMIT 1");
        assertEngineAnswer(refused, "SELECT p.a FROM ix_plain p JOIN ix_glue_t x ON TRUE");
        assertEngineAnswer(refused, "SELECT a FROM ix_plain WHERE a IN (SELECT 1 FROM ix_glue_t)");
        assertEngineAnswer(refused, "WITH c AS (SELECT * FROM ix_glue_t) SELECT COUNT(*) FROM c");
        assertEngineAnswer(refused, "CREATE TABLE ix_copy AS SELECT * FROM ix_glue_t");
        // A view over it would have no columns to tell: it is refused as it is created, and the view there stands.
        assertEngineAnswer(refused, "CREATE VIEW ix_view AS SELECT * FROM ix_glue_t");
        assertEngineAnswer(refused, "CREATE VIEW ix_view (n) AS SELECT COUNT(*) FROM ix_glue_t");
        assertEngineAnswer("View IX_VIEW successfully created.", "CREATE VIEW ix_view AS SELECT a FROM ix_plain");
        assertEngineAnswer(refused, "CREATE OR REPLACE VIEW ix_view AS SELECT p.a FROM ix_plain p JOIN ix_glue_t ON TRUE");
        assertEngineAnswer("1", "SELECT * FROM ix_view");
        assertEngineAnswer(refused, "INSERT INTO ix_plain SELECT 1 FROM ix_glue_t");
        assertEngineAnswer(refused, "INSERT INTO ix_glue_t VALUES (1)");
        assertEngineAnswer(refused, "INSERT OVERWRITE INTO ix_glue_t SELECT a FROM ix_plain");
        assertEngineAnswer(refused, "UPDATE ix_glue_t SET a = 1");
        assertEngineAnswer(refused, "DELETE FROM ix_glue_t");
        assertEngineAnswer(refused, "MERGE INTO ix_glue_t t USING ix_plain s ON TRUE WHEN MATCHED THEN DELETE");
        assertEngineAnswer(refused, "CREATE ICEBERG TABLE ix_clone CLONE ix_glue_t");
        assertEngineAnswer(refused, "CREATE STREAM ix_stream ON TABLE ix_glue_t");
        assertEngineAnswer(refused, "COPY INTO ix_glue_t FROM @~/ix_files");
        // The table it is joined with is read as ever.
        assertEngineAnswer("1", "SELECT COUNT(*) FROM ix_plain");
    }

    @Test
    public void whatEachCatalogAsksFor() {
        final String create = "CREATE ICEBERG TABLE ix_glue_t EXTERNAL_VOLUME = 'ix_vol' ";
        final String missing = "REFUSED SQL compilation error: | Missing option(s): [";
        final String invalid = "REFUSED SQL compilation error: | invalid property '";
        final String kind = "' for 'ICEBERG_TABLE'";
        assertEngineAnswer(missing + "CATALOG_TABLE_NAME]", create + "CATALOG = 'ix_glue'");
        assertEngineAnswer(missing + "CATALOG_TABLE_NAME]", create + "CATALOG = 'ix_glue' CATALOG_NAMESPACE = 'n'");
        assertEngineAnswer(missing + "CATALOG_TABLE_NAME]", create + "CATALOG = 'ix_rest' COMMENT = 'c'");
        assertEngineAnswer(missing + "CATALOG_TABLE_NAME]", create + "CATALOG = 'ix_glue' CATALOG_TABLE_NAME = ''");
        assertEngineAnswer(missing + "METADATA_FILE_PATH]", create + "CATALOG = 'ix_files'");
        assertEngineAnswer(missing + "BASE_LOCATION]", create + "CATALOG = 'ix_delta'");
        // What names the table in another kind of catalog is no property of this one.
        assertEngineAnswer(invalid + "METADATA_FILE_PATH" + kind,
            create + "CATALOG = 'ix_glue' CATALOG_TABLE_NAME = 't' METADATA_FILE_PATH = 'm.json'");
        assertEngineAnswer(invalid + "BASE_LOCATION" + kind,
            create + "CATALOG = 'ix_rest' CATALOG_TABLE_NAME = 't' BASE_LOCATION = 'b/'");
        assertEngineAnswer(invalid + "CATALOG_TABLE_NAME" + kind,
            create + "CATALOG = 'ix_files' CATALOG_TABLE_NAME = 't' METADATA_FILE_PATH = 'm.json'");
        assertEngineAnswer(invalid + "CATALOG_NAMESPACE" + kind,
            create + "CATALOG = 'ix_files' METADATA_FILE_PATH = 'm.json' CATALOG_NAMESPACE = 'n'");
        assertEngineAnswer(invalid + "METADATA_FILE_PATH" + kind,
            create + "CATALOG = 'ix_delta' BASE_LOCATION = 'b/' METADATA_FILE_PATH = 'm.json'");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value [5] for parameter 'CATALOG_TABLE_NAME'",
            create + "CATALOG = 'ix_glue' CATALOG_TABLE_NAME = 5");
        // The catalog is an integration that is there, on a volume that is there.
        assertEngineAnswer("REFUSED Catalog integration ix_none either does not exist or is not of type CATALOG."
            + " Please verify that catalog integration is valid.", create + "CATALOG = 'ix_none'"
            + " CATALOG_TABLE_NAME = 't'");
        assertRefusedHolding("External volume 'IX_NONE' does not exist or not authorized.",
            "CREATE ICEBERG TABLE ix_glue_t EXTERNAL_VOLUME = 'ix_none' CATALOG = 'ix_glue' CATALOG_TABLE_NAME = 't'");
        assertEngineAnswer("REFUSED Iceberg table IX_GLUE_T must have the table parameter EXTERNAL_VOLUME defined on"
            + " the table, schema, database, or account.",
            "CREATE ICEBERG TABLE ix_glue_t CATALOG = 'ix_glue' CATALOG_TABLE_NAME = 't'");
        // A table Snowflake manages is written with its columns.
        assertEngineAnswer("REFUSED SQL compilation error: | Missing column specification",
            create + "CATALOG = 'SNOWFLAKE' BASE_LOCATION = 'b/'");
        assertEngineAnswer("REFUSED SQL compilation error: | Missing column specification",
            "CREATE ICEBERG TABLE ix_glue_t COMMENT = 'no columns'");
        // And one a catalog integration manages without them, as before.
        assertEngineAnswer("REFUSED SQL compilation error: Column specifications are only allowed for Iceberg tables"
            + " using the Snowflake catalog or Iceberg tables created within a catalog-linked database.",
            "CREATE ICEBERG TABLE ix_glue_t (a INT) EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_glue'"
                + " CATALOG_TABLE_NAME = 't'");
        assertEngineAnswer("", "SHOW ICEBERG TABLES LIKE 'IX_%'");
    }

    @Test
    public void aTableOfNoShapeStaysASyntaxError() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 30 unexpected '<EOF>'.",
            "CREATE ICEBERG TABLE ix_glue_t");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 22 unexpected '<EOF>'.",
            "CREATE TABLE ix_glue_t");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 36 unexpected '<EOF>'.",
            "CREATE TABLE ix_glue_t COMMENT = 'x'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected ';'.",
            "CREATE HYBRID TABLE ix_glue_t; SELECT 1");
        // The options end the statement only where it ends: a statement run on behind them is not read.
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 78 unexpected 'SELECT'.",
            "CREATE ICEBERG TABLE ix_glue_t EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_glue' SELECT 1");
    }

    @Test
    public void theCatalogDefinesWhatElseTheTableTakes() {
        engine.execute("CREATE ICEBERG TABLE ix_glue_t EXTERNAL_VOLUME = 'ix_vol' CATALOG = 'ix_glue'"
            + " CATALOG_TABLE_NAME = 'glue_orders'");
        // It is refreshed from its catalog as an externally managed table is: there is nothing here to bring up to date.
        assertEngineAnswer(OK, "ALTER ICEBERG TABLE ix_glue_t REFRESH");
        assertEngineAnswer(OK, "ALTER ICEBERG TABLE ix_glue_t SET COMMENT = 'from glue'");
        assertEngineAnswer("from glue", "SHOW ICEBERG TABLES LIKE 'IX_GLUE_T' ->> SELECT \"comment\" FROM $1");
        assertEngineAnswer("IX_GLUE_T successfully dropped.", "DROP ICEBERG TABLE ix_glue_t");
        assertEngineAnswer("", "SHOW ICEBERG TABLES LIKE 'IX_GLUE_T'");
        engine.execute("UNDROP ICEBERG TABLE ix_glue_t");
        assertEngineAnswer("IX_GLUE|glue_orders", "SHOW ICEBERG TABLES LIKE 'IX_GLUE_T' ->> SELECT \"catalog_name\","
            + " \"catalog_table_name\" FROM $1");
    }

    @Test
    public void aNameQuotedInsideTheTextIsThatNameExactly() {
        // A client may write the volume's and the catalog's name as a quoted identifier inside the text.
        assertEngineAnswer("Table IX_QUOTED successfully created.", "CREATE ICEBERG TABLE ix_quoted"
            + " EXTERNAL_VOLUME = '\"IX_VOL\"' CATALOG = '\"IX_GLUE\"' CATALOG_TABLE_NAME = 't'");
        assertEngineAnswer("IX_VOL|IX_GLUE", "SHOW ICEBERG TABLES LIKE 'IX_QUOTED' ->> SELECT"
            + " \"external_volume_name\", \"catalog_name\" FROM $1");
        engine.execute("DROP ICEBERG TABLE ix_quoted");
        assertEngineAnswer("Table IX_QUOTED successfully created.", "CREATE ICEBERG TABLE ix_quoted (id NUMBER(38,0),"
            + " name STRING) EXTERNAL_VOLUME = '\"IX_VOL\"' CATALOG = 'SNOWFLAKE' BASE_LOCATION = 'it/'");
        assertEngineAnswer("IX_VOL|SNOWFLAKE|MANAGED", "SHOW ICEBERG TABLES LIKE 'IX_QUOTED' ->> SELECT"
            + " \"external_volume_name\", \"catalog_name\", \"iceberg_table_type\" FROM $1");
        // The quotes make the name exact: a volume created unquoted is not found by another case.
        assertRefusedHolding("External volume '\"ix_vol\"' does not exist or not authorized.",
            "CREATE ICEBERG TABLE ix_other (a INT) EXTERNAL_VOLUME = '\"ix_vol\"' CATALOG = 'SNOWFLAKE'");
    }
}
