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

package dev.frostlake.functions;

import dev.frostlake.BaseDatabaseTest;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The system functions that check an object against the outside world it points at: SYSTEM$VERIFY_EXTERNAL_VOLUME,
 * SYSTEM$VALIDATE_STORAGE_INTEGRATION, SYSTEM$VERIFY_CATALOG_INTEGRATION and SYSTEM$EXTERNAL_TABLE_PIPE_STATUS answer
 * a text that reads as a JSON object of the shape each documents, and SYSTEM$GENERATE_SCIM_ACCESS_TOKEN a new token
 * on each call. Each counts its arguments, answers NULL for a NULL name and refuses an object that is not there or
 * is of another kind. There is no storage, catalog or identity provider behind an embedded engine, so an object
 * that is there passes every check.
 */
public class IntegrationCheckFunctionsTest extends BaseDatabaseTest {
    private String cell(final String sql) {
        return StatementAnswers.firstRowOf(engine, sql).get(0);
    }

    @Test
    public void anExternalVolumesVerificationIsAJsonObject() {
        engine.execute("CREATE EXTERNAL VOLUME icf_vol STORAGE_LOCATIONS = ((NAME = 'loc1' STORAGE_PROVIDER = 'S3'"
            + " STORAGE_BASE_URL = 's3://bucket/path/' STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::1:role/r'))");
        try {
            assertEquals("OBJECT", cell("SELECT TYPEOF(PARSE_JSON(SYSTEM$VERIFY_EXTERNAL_VOLUME('icf_vol')))"));
        } finally {
            engine.execute("DROP EXTERNAL VOLUME IF EXISTS icf_vol");
        }
    }

    @Test
    public void aStorageIntegrationsValidationIsAJsonObject() {
        engine.execute("CREATE STORAGE INTEGRATION icf_si TYPE = EXTERNAL_STAGE STORAGE_PROVIDER = 'S3'"
            + " STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::001234567890:role/r' STORAGE_ALLOWED_LOCATIONS = ('s3://b/')"
            + " ENABLED = TRUE");
        try {
            assertEquals("OBJECT", cell("SELECT TYPEOF(PARSE_JSON("
                + "SYSTEM$VALIDATE_STORAGE_INTEGRATION('ICF_SI', 's3://b/', 'validate.txt', 'list')))"));
        } finally {
            engine.execute("DROP INTEGRATION IF EXISTS icf_si");
        }
    }

    @Test
    public void aCatalogIntegrationsVerificationIsAJsonObject() {
        engine.execute("CREATE CATALOG INTEGRATION icf_cat CATALOG_SOURCE = OBJECT_STORE TABLE_FORMAT = ICEBERG"
            + " ENABLED = TRUE");
        try {
            assertEquals("OBJECT", cell("SELECT TYPEOF(PARSE_JSON(SYSTEM$VERIFY_CATALOG_INTEGRATION('ICF_CAT')))"));
        } finally {
            engine.execute("DROP INTEGRATION IF EXISTS icf_cat");
        }
    }

    @Test
    public void anExternalTablesPipeStatusNamesItsExecutionState() {
        engine.execute("CREATE STAGE icf_stg URL = 's3://bucket/path/'");
        engine.execute("CREATE EXTERNAL TABLE icf_et (c1 VARCHAR AS ((value:c1::varchar))) LOCATION = @icf_stg"
            + " REFRESH_ON_CREATE = false AUTO_REFRESH = false FILE_FORMAT = (TYPE = CSV)");
        assertEquals("OBJECT", cell("SELECT TYPEOF(PARSE_JSON(SYSTEM$EXTERNAL_TABLE_PIPE_STATUS('icf_et')))"));
        assertEquals("RUNNING",
            cell("SELECT PARSE_JSON(SYSTEM$EXTERNAL_TABLE_PIPE_STATUS('icf_et')):executionState::VARCHAR"));
    }

    @Test
    public void eachScimTokenIsNew() {
        engine.execute("CREATE SECURITY INTEGRATION icf_scim TYPE = SCIM ENABLED = TRUE SCIM_CLIENT = 'GENERIC'"
            + " RUN_AS_ROLE = 'GENERIC_SCIM_PROVISIONER'");
        try {
            assertEquals("[true, false]", StatementAnswers.firstRowOf(engine,
                "SELECT LENGTH(SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('ICF_SCIM')) > 0, "
                    + "SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('ICF_SCIM') = SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('ICF_SCIM')")
                .toString());
        } finally {
            engine.execute("DROP INTEGRATION IF EXISTS icf_scim");
        }
    }

    private String refusal(final String sql) {
        return StatementAnswers.refusalOf(engine, sql);
    }

    private static String countRefusal(final boolean tooFew, final String call, final int expected, final int got) {
        return "SQL compilation error: error line 1 at position 7\n" + (tooFew ? "not enough" : "too many")
            + " arguments for function [" + call + "]" + (tooFew ? "," : "") + " expected " + expected + ", got " + got;
    }

    @Test
    public void eachFunctionCountsItsArguments() {
        final String[] oneName = {"SYSTEM$VERIFY_EXTERNAL_VOLUME", "SYSTEM$VERIFY_CATALOG_INTEGRATION",
            "SYSTEM$EXTERNAL_TABLE_PIPE_STATUS", "SYSTEM$GENERATE_SCIM_ACCESS_TOKEN"};
        for (final String function : oneName) {
            assertEquals(countRefusal(true, function + "()", 1, 0), refusal("SELECT " + function + "()"));
            assertEquals(countRefusal(false, function + "('A', 'B')", 1, 2),
                refusal("SELECT " + function + "('A', 'B')"));
        }
        assertEquals(countRefusal(true, "SYSTEM$VALIDATE_STORAGE_INTEGRATION()", 4, 0),
            refusal("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION()"));
        assertEquals(countRefusal(true, "SYSTEM$VALIDATE_STORAGE_INTEGRATION('A', 's3://b/', 'f.txt')", 4, 3),
            refusal("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION('A', 's3://b/', 'f.txt')"));
        assertEquals(countRefusal(false, "SYSTEM$VALIDATE_STORAGE_INTEGRATION('A', 's3://b/', 'f.txt', 'all', 1)", 4, 5),
            refusal("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION('A', 's3://b/', 'f.txt', 'all', 1)"));
    }

    @Test
    public void anObjectThatIsNotThereIsRefused() {
        assertEquals("SQL compilation error:\nExternal volume 'NOSUCH' does not exist or not authorized.",
            refusal("SELECT SYSTEM$VERIFY_EXTERNAL_VOLUME('nosuch')"));
        assertEquals("SQL compilation error:\nIntegration 'NOSUCH' does not exist or not authorized.",
            refusal("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION('NOSUCH', 's3://b/', 'f.txt', 'all')"));
        assertEquals("SQL compilation error:\nIntegration 'NOSUCH' does not exist or not authorized.",
            refusal("SELECT SYSTEM$VERIFY_CATALOG_INTEGRATION('NOSUCH')"));
        assertEquals("SQL compilation error:\nIntegration 'NOSUCH' does not exist or not authorized.",
            refusal("SELECT SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('NOSUCH')"));
        assertEquals("SQL compilation error:\nExternal table 'TEST_DB.TEST_SCHEMA.NOSUCH' does not exist or not "
            + "authorized. Your primary role SYSADMIN must have at least one privilege granted on TABLE "
            + "TEST_DB.TEST_SCHEMA.NOSUCH.", refusal("SELECT SYSTEM$EXTERNAL_TABLE_PIPE_STATUS('nosuch')"));
        assertEquals("SQL compilation error:\nDatabase 'ICF_NODB' does not exist or not authorized. Your primary role "
            + "SYSADMIN must have USAGE or any other privilege granted on DATABASE ICF_NODB.",
            refusal("SELECT SYSTEM$EXTERNAL_TABLE_PIPE_STATUS('icf_nodb.s.t')"));
    }

    @Test
    public void aNullNameAnswersNull() {
        assertEquals("[null, null, null, null]", StatementAnswers.firstRowOf(engine,
            "SELECT SYSTEM$VERIFY_EXTERNAL_VOLUME(NULL), SYSTEM$VERIFY_CATALOG_INTEGRATION(NULL), "
                + "SYSTEM$EXTERNAL_TABLE_PIPE_STATUS(NULL), SYSTEM$GENERATE_SCIM_ACCESS_TOKEN(NULL)").toString());
        assertEquals("[null, null]", StatementAnswers.firstRowOf(engine,
            "SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION(NULL, 's3://b/', 'f.txt', 'all'), "
                + "SYSTEM$VALIDATE_STORAGE_INTEGRATION('NOSUCH', 's3://b/', 'f.txt', NULL)").toString());
    }

    @Test
    public void eachAnswerIsATextOfNoWidth() {
        assertEquals("[VARCHAR[LOB], VARCHAR[LOB], VARCHAR[LOB], VARCHAR[LOB], VARCHAR[LOB]]",
            StatementAnswers.firstRowOf(engine, "SELECT SYSTEM$TYPEOF(SYSTEM$VERIFY_EXTERNAL_VOLUME('v')), "
                + "SYSTEM$TYPEOF(SYSTEM$VALIDATE_STORAGE_INTEGRATION('I', 's3://b/', 'f.txt', 'all')), "
                + "SYSTEM$TYPEOF(SYSTEM$VERIFY_CATALOG_INTEGRATION('I')), "
                + "SYSTEM$TYPEOF(SYSTEM$EXTERNAL_TABLE_PIPE_STATUS('t')), "
                + "SYSTEM$TYPEOF(SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('I'))").toString());
    }

    @Test
    public void anExternalVolumesVerificationTellsItsActiveLocationAndEachStep() {
        engine.execute("CREATE EXTERNAL VOLUME icf_s3 STORAGE_LOCATIONS = ((NAME = 'loc1' STORAGE_PROVIDER = 'S3'"
            + " STORAGE_BASE_URL = 's3://bucket/path/' STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::1:role/r'))");
        engine.execute("CREATE EXTERNAL VOLUME icf_ro STORAGE_LOCATIONS = ((NAME = 'ro1' STORAGE_PROVIDER = 'GCS'"
            + " STORAGE_BASE_URL = 'gcs://bucket/ro/')) ALLOW_WRITES = FALSE");
        engine.execute("CREATE EXTERNAL VOLUME icf_az STORAGE_LOCATIONS = ((NAME = 'az1' STORAGE_PROVIDER = 'AZURE'"
            + " STORAGE_BASE_URL = 'azure://acct.blob.core.windows.net/c/p/'"
            + " AZURE_TENANT_ID = 'a123b4c5-1234-123a-a12b-1a23b45678c9'))");
        try {
            assertEquals("""
                {
                  "success": true,
                  "storageLocationSelectionResult": "PASSED",
                  "storageLocationName": "loc1",
                  "servicePrincipalProperties": "",
                  "location": "s3://bucket/path/",
                  "region": "",
                  "writeResult": "PASSED",
                  "readResult": "PASSED",
                  "listResult": "PASSED",
                  "deleteResult": "PASSED",
                  "awsRoleArnValidationResult": "PASSED",
                  "azureGetUserDelegationKeyResult": "SKIPPED"
                }""", cell("SELECT SYSTEM$VERIFY_EXTERNAL_VOLUME('icf_s3')"));
            assertEquals("""
                {
                  "success": true,
                  "storageLocationSelectionResult": "PASSED",
                  "storageLocationName": "ro1",
                  "servicePrincipalProperties": "",
                  "location": "gcs://bucket/ro/",
                  "region": "",
                  "writeResult": "SKIPPED",
                  "readResult": "SKIPPED",
                  "listResult": "SKIPPED",
                  "deleteResult": "SKIPPED",
                  "awsRoleArnValidationResult": "SKIPPED",
                  "azureGetUserDelegationKeyResult": "SKIPPED"
                }""", cell("SELECT SYSTEM$VERIFY_EXTERNAL_VOLUME('ICF_RO')"),
                "a volume that allows no writes skips the file steps");
            assertEquals("""
                {
                  "success": true,
                  "storageLocationSelectionResult": "PASSED",
                  "storageLocationName": "az1",
                  "servicePrincipalProperties": "",
                  "location": "azure://acct.blob.core.windows.net/c/p/",
                  "storageAccount": "acct",
                  "region": "",
                  "writeResult": "PASSED",
                  "readResult": "PASSED",
                  "listResult": "PASSED",
                  "deleteResult": "PASSED",
                  "awsRoleArnValidationResult": "SKIPPED",
                  "azureGetUserDelegationKeyResult": "PASSED"
                }""", cell("SELECT SYSTEM$VERIFY_EXTERNAL_VOLUME('icf_az')"));
            assertEquals("SQL compilation error:\nExternal volume 'icf_s3' does not exist or not authorized.",
                refusal("SELECT SYSTEM$VERIFY_EXTERNAL_VOLUME('\"icf_s3\"')"),
                "the name is read as an identifier is, a quoted one exactly");
        } finally {
            engine.execute("DROP EXTERNAL VOLUME IF EXISTS icf_s3");
            engine.execute("DROP EXTERNAL VOLUME IF EXISTS icf_ro");
            engine.execute("DROP EXTERNAL VOLUME IF EXISTS icf_az");
        }
    }

    @Test
    public void aStorageIntegrationsValidationReportsTheActionsAskedFor() {
        engine.execute("CREATE STORAGE INTEGRATION icf_val TYPE = EXTERNAL_STAGE STORAGE_PROVIDER = 'S3'"
            + " STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::001234567890:role/r' STORAGE_ALLOWED_LOCATIONS = ('s3://b/')"
            + " ENABLED = TRUE");
        try {
            assertEquals("""
                {
                  "status" : "success",
                  "actions" : {
                    "LIST" : {
                      "status" : "success"
                    }
                  }
                }""", cell("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION('ICF_VAL', 's3://b/', 'validate.txt', 'list')"));
            assertEquals("""
                {
                  "status" : "success",
                  "actions" : {
                    "READ" : {
                      "status" : "success"
                    },
                    "DELETE" : {
                      "status" : "success"
                    },
                    "LIST" : {
                      "status" : "success"
                    },
                    "WRITE" : {
                      "status" : "success"
                    }
                  }
                }""", cell("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION('ICF_VAL', 's3://b/', 'validate.txt', 'all')"));
            assertEquals("SQL compilation error:\nInvalid value [bogus] for function "
                + "'SYSTEM$VALIDATE_STORAGE_INTEGRATION', parameter 4: must be one of read, write, list, delete, all",
                refusal("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION('ICF_VAL', 's3://b/', 'validate.txt', 'bogus')"));
            assertEquals("SQL compilation error:\nIntegration 'icf_val' does not exist or not authorized.",
                refusal("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION('icf_val', 's3://b/', 'validate.txt', 'all')"),
                "an integration is named as it is stored");
            assertEquals("SQL compilation error:\nIntegration 'ICF_VAL' does not exist or not authorized.",
                refusal("SELECT SYSTEM$VERIFY_CATALOG_INTEGRATION('ICF_VAL')"),
                "a storage integration is no catalog integration");
            assertEquals("SQL compilation error:\nIntegration 'ICF_VAL' does not exist or not authorized.",
                refusal("SELECT SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('ICF_VAL')"),
                "nor a SCIM integration");
        } finally {
            engine.execute("DROP INTEGRATION IF EXISTS icf_val");
        }
    }

    @Test
    public void aCatalogIntegrationThatIsThereVerifies() {
        engine.execute("CREATE CATALOG INTEGRATION icf_ver CATALOG_SOURCE = OBJECT_STORE TABLE_FORMAT = ICEBERG"
            + " ENABLED = TRUE");
        try {
            assertEquals("{\n  \"success\" : true\n}", cell("SELECT SYSTEM$VERIFY_CATALOG_INTEGRATION('ICF_VER')"));
            assertEquals("SQL compilation error:\nIntegration 'ICF_VER' does not exist or not authorized.",
                refusal("SELECT SYSTEM$VALIDATE_STORAGE_INTEGRATION('ICF_VER', 's3://b/', 'f.txt', 'all')"),
                "a catalog integration is no storage integration");
        } finally {
            engine.execute("DROP INTEGRATION IF EXISTS icf_ver");
        }
    }

    @Test
    public void onlyAnExternalTableHasAPipeStatus() {
        engine.execute("CREATE STAGE icf_pstg URL = 's3://bucket/path/'");
        engine.execute("CREATE EXTERNAL TABLE icf_pet (c1 VARCHAR AS ((value:c1::varchar))) LOCATION = @icf_pstg"
            + " REFRESH_ON_CREATE = false AUTO_REFRESH = false FILE_FORMAT = (TYPE = CSV)");
        engine.execute("CREATE TABLE icf_plain (a INT)");
        assertEquals("{\"executionState\":\"RUNNING\",\"pendingFileCount\":0}",
            cell("SELECT SYSTEM$EXTERNAL_TABLE_PIPE_STATUS('icf_pet')"));
        assertEquals("{\"executionState\":\"RUNNING\",\"pendingFileCount\":0}",
            cell("SELECT SYSTEM$EXTERNAL_TABLE_PIPE_STATUS('test_db.test_schema.ICF_PET')"));
        assertEquals("SQL compilation error:\nExternal table 'TEST_DB.TEST_SCHEMA.ICF_PLAIN' does not exist or not "
            + "authorized. Your primary role SYSADMIN must have at least one privilege granted on TABLE "
            + "TEST_DB.TEST_SCHEMA.ICF_PLAIN.", refusal("SELECT SYSTEM$EXTERNAL_TABLE_PIPE_STATUS('icf_plain')"));
    }

    @Test
    public void aScimTokenIsTheTokenItself() {
        engine.execute("CREATE SECURITY INTEGRATION icf_tok TYPE = SCIM ENABLED = TRUE SCIM_CLIENT = 'GENERIC'"
            + " RUN_AS_ROLE = 'GENERIC_SCIM_PROVISIONER'");
        try {
            assertEquals("[true, true]", StatementAnswers.firstRowOf(engine,
                "SELECT STARTSWITH(SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('ICF_TOK'), 'ver:1-hint:'), "
                    + "TRY_PARSE_JSON(SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('ICF_TOK')) IS NULL").toString(),
                "a text that is no JSON document");
            assertEquals("SQL compilation error:\nIntegration 'icf_tok' does not exist or not authorized.",
                refusal("SELECT SYSTEM$GENERATE_SCIM_ACCESS_TOKEN('icf_tok')"));
        } finally {
            engine.execute("DROP INTEGRATION IF EXISTS icf_tok");
        }
    }
}
