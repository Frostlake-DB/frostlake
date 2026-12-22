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
 * CREATE STAGE forms (live-verified): a location written after blanks stands on what follows them and is told as
 * written, USE_PRIVATELINK_ENDPOINT is an S3 stage's switch, and CREATE OR ALTER STAGE creates the stage or makes
 * the one there the stage it writes.
 */
public class StageCreateFormsTest extends MeasuredCellsTestSupport {

    private static final String GOVERNMENT = "REFUSED SQL compilation error: on non-Government deployments, using an "
        + "S3GOV storage location is not allowed.";
    private static final String PROVIDER =
        "REFUSED Unsupported feature 'CREATE OR ALTER STAGE change storage provider of external stage'.";
    private static final String INTERNAL = "REFUSED SQL compilation error: | Cannot set URL, credentials, or "
        + "encryption key of an internal or temporary stage.";
    private static final String EXECUTED = "Statement executed successfully.";
    private static final String DESCRIBED = " ->> SELECT \"parent_property\" || '.' || \"property\" || '=' || "
        + "\"property_value\" FROM $1 WHERE \"parent_property\" IN ('DIRECTORY', 'PRIVATELINK', 'STAGE_LOCATION') "
        + "OR \"property\" = 'TYPE' ORDER BY 1";
    private static final String SHOWN = " ->> SELECT \"url\" || '|' || \"comment\" || '|' || \"has_credentials\" || "
        + "'|' || \"type\" || '|' || \"directory_enabled\" FROM $1";

    private static String unset(final String property) {
        return "REFUSED SQL compilation error: | Invalid operation Cannot unset property '" + property
            + "' in CREATE OR ALTER.";
    }

    private static String privateLink(final String kind) {
        return "REFUSED SQL compilation error: Privatelink endpoints are not supported with '" + kind
            + "' locations on 'aws' platform.";
    }

    @Test
    public void aLocationAfterBlanksIsToldAsWritten() {
        assertCells(new String[][] {
            {"CREATE STAGE sa2 URL='   s3://bucket/x/'", "Stage area SA2 successfully created."},
            {"SHOW STAGES LIKE 'SA2'" + SHOWN, "   s3://bucket/x/||N|EXTERNAL|N"},
            {"DESC STAGE sa2" + DESCRIBED, String.join(" ;; ", "DIRECTORY.AUTO_REFRESH=false", "DIRECTORY.ENABLE=false",
                "PRIVATELINK.USE_PRIVATELINK_ENDPOINT=false", "STAGE_FILE_FORMAT.TYPE=CSV",
                "STAGE_LOCATION.URL=[\"   s3://bucket/x/\"]")},
            {"CREATE STAGE pq23 URL='\ts3://bucket/'", "Stage area PQ23 successfully created."},
            {"CREATE STAGE w1 URL=' azure://acct.blob.core.windows.net/c/'", "Stage area W1 successfully created."},
            {"CREATE STAGE sg8 URL=' s3gov://bucket/'", GOVERNMENT},
            {"CREATE STAGE sa9 URL=' foo://bucket/'",
                "REFUSED SQL compilation error: | invalid URL prefix found in: 'foo://bucket/'"},
            {"CREATE STAGE w3 URL=' s3:/bucket/'", "REFUSED SQL compilation error: | invalid URL: s3:/bucket/"},
            {"CREATE STAGE w17 URL='  file:///tmp/x/'",
                "REFUSED SQL compilation error: | invalid URL prefix found in: '  file:///tmp/x/'"},
            {"CREATE STAGE w14 URL=' s3://bucket/' CREDENTIALS=(AZURE_SAS_TOKEN='t')",
                "REFUSED SQL compilation error: | Invalid AWS external stage credentials specified. Provide only "
                + "AWS_KEY_ID, AWS_SECRET_KEY, and optionally AWS_TOKEN."},
            {"CREATE STAGE w6 URL=' s3://bucket/'",
                "REFUSED SQL compilation error: | invalid URL prefix found in: ' s3://bucket/'"},
            {"CREATE STAGE wps URL='s3://bucket/'", "Stage area WPS successfully created."},
            {"ALTER STAGE wps SET URL=' s3gov://bucket/'", EXECUTED},
            {"SHOW STAGES LIKE 'WPS'" + SHOWN, " s3gov://bucket/||N|EXTERNAL|N"},
            {"ALTER STAGE wps SET URL=' foo://x/'",
                "REFUSED SQL compilation error: | invalid URL prefix found in: 'foo://x/'"},
        });
    }

    @Test
    public void privateLinkIsAnS3StagesSwitch() {
        assertCells(new String[][] {
            {"CREATE STAGE sp1 URL='s3://bucket/' USE_PRIVATELINK_ENDPOINT=TRUE", "Stage area SP1 successfully created."},
            {"DESC STAGE sp1" + DESCRIBED, String.join(" ;; ", "DIRECTORY.AUTO_REFRESH=false", "DIRECTORY.ENABLE=false",
                "PRIVATELINK.USE_PRIVATELINK_ENDPOINT=true", "STAGE_FILE_FORMAT.TYPE=CSV",
                "STAGE_LOCATION.URL=[\"s3://bucket/\"]")},
            {"ALTER STAGE sp1 SET USE_PRIVATELINK_ENDPOINT=FALSE", EXECUTED},
            {"DESC STAGE sp1 ->> SELECT \"property_value\" FROM $1 WHERE \"parent_property\" = 'PRIVATELINK'", "false"},
            {"CREATE STAGE sp12 USE_PRIVATELINK_ENDPOINT=TRUE URL='s3://bucket/'",
                "Stage area SP12 successfully created."},
            {"CREATE STAGE sp14 URL='s3://bucket/' use_privatelink_endpoint=true",
                "Stage area SP14 successfully created."},
            {"CREATE STAGE sp9 URL='s3://bucket/' USE_PRIVATELINK_ENDPOINT=TRUE USE_PRIVATELINK_ENDPOINT=FALSE",
                "Stage area SP9 successfully created."},
            {"CREATE STAGE gs19 URL='s3gov://bucket/' USE_PRIVATELINK_ENDPOINT=TRUE", GOVERNMENT},
            {"CREATE STAGE sp3 USE_PRIVATELINK_ENDPOINT=TRUE", privateLink("Internal Snowflake Stage")},
            {"CREATE STAGE pi3 USE_PRIVATELINK_ENDPOINT=FALSE", privateLink("Internal Snowflake Stage")},
            {"CREATE STAGE pz URL='azure://acct.blob.core.windows.net/c/' USE_PRIVATELINK_ENDPOINT=FALSE",
                privateLink("Azure Storage")},
            {"CREATE STAGE sp6 URL='s3://bucket/' USE_PRIVATELINK_ENDPOINT='x'",
                "REFUSED SQL compilation error: | invalid value ['x'] for parameter 'USE_PRIVATELINK_ENDPOINT'"},
            {"CREATE STAGE sp7 URL='s3://bucket/' USE_PRIVATELINK_ENDPOINT=1",
                "REFUSED SQL compilation error: | invalid value [1] for parameter 'USE_PRIVATELINK_ENDPOINT'"},
            {"CREATE STAGE pq12 URL='s3://bucket/' USE_PRIVATELINK_ENDPOINT=yes",
                "REFUSED SQL compilation error: | invalid value [yes] for parameter 'USE_PRIVATELINK_ENDPOINT'"},
            {"CREATE STAGE pq17 URL='s3://bucket/' \"USE_PRIVATELINK_ENDPOINT\"=TRUE",
                "REFUSED SQL compilation error: | invalid property '\"USE_PRIVATELINK_ENDPOINT\"' for 'STAGE'"},
            {"CREATE STAGE pi", "Stage area PI successfully created."},
            {"ALTER STAGE pi SET USE_PRIVATELINK_ENDPOINT=TRUE", privateLink("Internal Snowflake Stage")},
            {"DESC STAGE pi" + DESCRIBED, String.join(" ;; ", "DIRECTORY.AUTO_REFRESH=false", "DIRECTORY.ENABLE=false",
                "STAGE_FILE_FORMAT.TYPE=CSV", "STAGE_LOCATION.URL=")},
        });
    }

    @Test
    public void createOrAlterCreatesAStageThatIsNotThere() {
        assertCells(new String[][] {
            {"CREATE OR ALTER STAGE m1", "Stage area M1 successfully created."},
            {"CREATE OR ALTER STAGE m2 URL='s3://bucket/'", "Stage area M2 successfully created."},
            {"CREATE OR ALTER TEMPORARY STAGE m5", "Stage area M5 successfully created."},
            {"CREATE OR ALTER STAGE gs17 URL='s3gov://bucket/'", GOVERNMENT},
            {"CREATE OR ALTER STAGE n6 URL='s3://bucket/' DIRECTORY=(ENABLE=TRUE)",
                "Stage area N6 successfully created."},
            {"DESC STAGE n6 ->> SELECT \"property\" || '=' || \"property_value\" FROM $1 "
                + "WHERE \"parent_property\" = 'DIRECTORY' ORDER BY 1",
                String.join(" ;; ", "AUTO_REFRESH=false", "ENABLE=true", "LAST_REFRESHED_ON=")},
            {"CREATE OR ALTER STAGE i7b DIRECTORY=(ENABLE=TRUE REFRESH_ON_CREATE=FALSE)",
                "REFUSED SQL compilation error: | Invalid operation Cannot use REFRESH_ON_CREATE option in CREATE OR "
                + "ALTER STAGE."},
            {"CREATE OR ALTER STAGE e16 USE_PRIVATELINK_ENDPOINT=TRUE", privateLink("Internal Snowflake Stage")},
            {"CREATE TAG tg1", "Tag TG1 successfully created."},
            {"CREATE OR ALTER STAGE e13 COMMENT='a' TAG (tg1='x')",
                "REFUSED CREATE OR ALTER does not support setting policies or tags."},
            {"CREATE OR ALTER STAGE IF NOT EXISTS oe9 URL='s3://bucket/b/'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 25 unexpected 'NOT'."},
            {"CREATE OR ALTER STAGE oe7 CLONE m1",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'm1'."},
            {"CREATE OR ALTER TRANSIENT STAGE e18",
                "REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected 'STAGE'."},
        });
    }

    @Test
    public void createOrAlterRewritesAnExternalStage() {
        assertCells(new String[][] {
            {"CREATE STAGE e1 URL='s3://bucket/a/' COMMENT='c' FILE_FORMAT=(TYPE=JSON) "
                + "CREDENTIALS=(AWS_KEY_ID='a' AWS_SECRET_KEY='b') USE_PRIVATELINK_ENDPOINT=TRUE "
                + "COPY_OPTIONS=(ON_ERROR=CONTINUE)", "Stage area E1 successfully created."},
            {"CREATE OR ALTER STAGE e1 URL='s3://bucket/b/'", unset("CREDENTIALS")},
            {"CREATE OR ALTER STAGE e1 COMMENT='z'", unset("URL")},
            {"CREATE OR ALTER STAGE e1 URL='azure://acct.blob.core.windows.net/c/'", PROVIDER},
            {"CREATE OR ALTER STAGE e1 URL='s3gov://bucket/'", PROVIDER},
            {"CREATE OR ALTER STAGE e1 URL='azure://acct.dfs.core.windows.net/c/'", PROVIDER},
            {"CREATE OR ALTER STAGE e1 URL='gcs://bucket/'",
                "REFUSED SQL compilation error: | Creation of stages with direct credentials, including accessing "
                + "public stages, has been forbidden for GCS stages. See your account administrator for details."},
            {"CREATE OR ALTER STAGE e1 URL='foo://bucket/'",
                "REFUSED SQL compilation error: | invalid URL prefix found in: 'foo://bucket/'"},
            {"CREATE OR ALTER STAGE e1 URL='s3://bucket/b/' FOO=1",
                "REFUSED SQL compilation error: | invalid property 'FOO' for 'STAGE'"},
            {"SHOW STAGES LIKE 'E1'" + SHOWN, "s3://bucket/a/|c|Y|EXTERNAL|N"},
            {"CREATE OR ALTER STAGE e1 URL='s3://bucket/b/' CREDENTIALS=(AWS_KEY_ID='z' AWS_SECRET_KEY='y')",
                EXECUTED},
            {"SHOW STAGES LIKE 'E1'" + SHOWN, "s3://bucket/b/||Y|EXTERNAL|N"},
            {"DESC STAGE e1" + DESCRIBED, String.join(" ;; ", "DIRECTORY.AUTO_REFRESH=false", "DIRECTORY.ENABLE=false",
                "PRIVATELINK.USE_PRIVATELINK_ENDPOINT=false", "STAGE_FILE_FORMAT.TYPE=CSV",
                "STAGE_LOCATION.URL=[\"s3://bucket/b/\"]")},
            {"DESC STAGE e1 ->> SELECT \"property_value\" FROM $1 WHERE \"property\" = 'ON_ERROR'", "ABORT_STATEMENT"},
            {"CREATE OR ALTER STAGE e1 URL='s3://bucket/b/' CREDENTIALS=(AWS_KEY_ID='z' AWS_SECRET_KEY='y') "
                + "DIRECTORY=(ENABLE=TRUE) COMMENT='n'", EXECUTED},
            {"SHOW STAGES LIKE 'E1'" + SHOWN, "s3://bucket/b/|n|Y|EXTERNAL|Y"},
            {"CREATE OR ALTER STAGE e1 URL=' s3://bucket/d/' CREDENTIALS=(AWS_KEY_ID='z' AWS_SECRET_KEY='y')",
                EXECUTED},
            {"SHOW STAGES LIKE 'E1'" + SHOWN, " s3://bucket/d/||Y|EXTERNAL|N"},
            {"CREATE STAGE e10 URL='s3://bucket/'", "Stage area E10 successfully created."},
            {"CREATE OR ALTER STAGE e10 URL='s3://bucket/' CREDENTIALS=(AWS_KEY_ID='z' AWS_SECRET_KEY='y') "
                + "COMMENT=NULL", EXECUTED},
            {"CREATE STAGE oz1 URL='azure://acct.blob.core.windows.net/c/'", "Stage area OZ1 successfully created."},
            {"CREATE OR ALTER STAGE oz1 URL='azure://acct2.blob.core.windows.net/d/'", EXECUTED},
            {"CREATE OR ALTER STAGE oz1 URL='s3://bucket/'", PROVIDER},
        });
    }

    @Test
    public void createOrAlterRewritesAnInternalStage() {
        assertCells(new String[][] {
            {"CREATE STAGE i1 COMMENT='a' DIRECTORY=(ENABLE=TRUE) FILE_FORMAT=(TYPE=JSON) "
                + "COPY_OPTIONS=(ON_ERROR=CONTINUE)", "Stage area I1 successfully created."},
            {"CREATE OR ALTER STAGE i1 COMMENT='b'", EXECUTED},
            {"SHOW STAGES LIKE 'I1'" + SHOWN, "|b|N|INTERNAL|N"},
            {"DESC STAGE i1" + DESCRIBED, String.join(" ;; ", "DIRECTORY.AUTO_REFRESH=false", "DIRECTORY.ENABLE=false",
                "STAGE_FILE_FORMAT.TYPE=CSV", "STAGE_LOCATION.URL=")},
            {"CREATE OR ALTER STAGE i1 ENCRYPTION=(TYPE='SNOWFLAKE_FULL')", EXECUTED},
            {"CREATE OR ALTER STAGE i1 ENCRYPTION=(TYPE='SNOWFLAKE_SSE')", INTERNAL},
            {"CREATE OR ALTER STAGE i1 USE_PRIVATELINK_ENDPOINT=TRUE", INTERNAL},
            {"CREATE OR ALTER STAGE i1 USE_PRIVATELINK_ENDPOINT=FALSE", EXECUTED},
            {"CREATE OR ALTER STAGE i1 CREDENTIALS=(AWS_KEY_ID='a' AWS_SECRET_KEY='b')", INTERNAL},
            {"CREATE OR ALTER STAGE i1 URL='s3://bucket/'", PROVIDER},
            {"CREATE OR ALTER STAGE i1 DIRECTORY=(ENABLE=TRUE REFRESH_ON_CREATE=TRUE)",
                "REFUSED SQL compilation error: | Invalid operation Cannot use REFRESH_ON_CREATE option in CREATE OR "
                + "ALTER STAGE."},
            {"CREATE STAGE isf ENCRYPTION=(TYPE='SNOWFLAKE_SSE')", "Stage area ISF successfully created."},
            {"CREATE OR ALTER STAGE isf", INTERNAL},
            {"CREATE OR ALTER STAGE isf ENCRYPTION=(TYPE='SNOWFLAKE_SSE') COMMENT='k'", EXECUTED},
            {"SHOW STAGES LIKE 'ISF'" + SHOWN, "|k|N|INTERNAL NO CSE|N"},
        });
    }

    @Test
    public void createOrAlterKeepsTheTags() {
        assertCells(new String[][] {
            {"CREATE TAG tg1", "Tag TG1 successfully created."},
            {"CREATE STAGE og1 URL='s3://bucket/' TAG (tg1='v')", "Stage area OG1 successfully created."},
            {"CREATE OR ALTER STAGE og1 URL='s3://bucket/' COMMENT='n'", EXECUTED},
            {"SELECT SYSTEM$GET_TAG('tg1', 'og1', 'stage')", "v"},
            {"CREATE OR ALTER STAGE og1 URL='s3://bucket/' TAG (tg1='x')",
                "REFUSED CREATE OR ALTER does not support setting policies or tags."},
        });
    }

    @Test
    public void createOrAlterPutsBackTheFormatOptionsItDoesNotWrite() {
        final String options = "DESC STAGE of1 ->> SELECT \"property\" || '=' || \"property_value\" FROM $1 WHERE "
            + "\"property\" IN ('TYPE', 'FIELD_DELIMITER', 'SKIP_HEADER') ORDER BY 1";
        assertEngineAnswer("Stage area OF1 successfully created.",
            "CREATE STAGE of1 FILE_FORMAT=(TYPE=CSV FIELD_DELIMITER=';' SKIP_HEADER=1)");
        assertEngineAnswer("FIELD_DELIMITER=; ;; SKIP_HEADER=1 ;; TYPE=CSV", options);
        assertEngineAnswer(EXECUTED, "CREATE OR ALTER STAGE of1 FILE_FORMAT=(TYPE=CSV SKIP_HEADER=2)");
        assertEngineAnswer("FIELD_DELIMITER=, ;; SKIP_HEADER=2 ;; TYPE=CSV", options);
        assertEngineAnswer(EXECUTED, "CREATE OR ALTER STAGE of1");
        assertEngineAnswer("FIELD_DELIMITER=, ;; SKIP_HEADER=0 ;; TYPE=CSV", options);
    }

    @Test
    public void createOrAlterOfAnExternalStageNeedsItsLocationForCredentials() {
        assertEngineAnswer("Stage area OC1 successfully created.",
            "CREATE STAGE oc1 URL='s3://bucket/a/' CREDENTIALS=(AWS_KEY_ID='a' AWS_SECRET_KEY='b')");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid stage (OC1): location not specified",
            "CREATE OR ALTER STAGE oc1 CREDENTIALS=(AWS_KEY_ID='a' AWS_SECRET_KEY='b')");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid stage (OC2): location not specified",
            "CREATE OR ALTER STAGE oc2 CREDENTIALS=(AWS_KEY_ID='a' AWS_SECRET_KEY='b')");
        assertEngineAnswer("s3://bucket/a/||Y|EXTERNAL|N", "SHOW STAGES LIKE 'OC1'" + SHOWN);
    }
}
