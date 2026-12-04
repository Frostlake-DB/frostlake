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
 * A CREATE STAGE on S3 in the Government cloud, its scheme in any case, is refused for this deployment once the rest
 * of its location is judged (live-verified): a file format, an encryption, a storage integration, an empty bucket and
 * an ENDPOINT are refused first. ALTER STAGE ... SET URL takes such a location, and a block refuses the CREATE when
 * it runs, not as it compiles.
 */
public class S3GovStageLocationTest extends MeasuredCellsTestSupport {

    private static final String GOVERNMENT = "REFUSED SQL compilation error: on non-Government deployments, using an "
        + "S3GOV storage location is not allowed.";

    @Test
    public void aGovernmentLocationIsRefused() {
        assertCells(new String[][] {
            {"CREATE STAGE sg URL='s3gov://bucket/path/'", GOVERNMENT},
            {"CREATE STAGE sg2 URL='S3GOV://bucket/path/'", GOVERNMENT},
            {"CREATE STAGE gs13 URL='S3Gov://bucket/'", GOVERNMENT},
            {"CREATE OR REPLACE STAGE sg3 URL='s3gov://bucket/' CREDENTIALS=(AWS_KEY_ID='a' AWS_SECRET_KEY='b')",
                GOVERNMENT},
            {"CREATE TEMPORARY STAGE gs10 URL='s3gov://bucket/'", GOVERNMENT},
            {"CREATE STAGE gs5 URL='s3gov://BUCKET/'", GOVERNMENT},
            {"CREATE STAGE gs12 URL='s3gov://bu_cket/'", GOVERNMENT},
            {"CREATE STAGE gs14 COMMENT='a' URL='s3gov://bucket/' COMMENT='b'", GOVERNMENT},
            {"CREATE STAGE gs16 URL='s3://bucket/' URL='s3gov://bucket/'", GOVERNMENT},
            {"CREATE STAGE gs15 URL='s3gov://bucket/' URL='s3://bucket/'", "Stage area GS15 successfully created."},
            {"CREATE STAGE sg5 URL='s3://bucket/path/'", "Stage area SG5 successfully created."},
            {"CREATE STAGE IF NOT EXISTS sg5 URL='s3gov://bucket/'", GOVERNMENT},
            {"ALTER STAGE sg5 SET URL='s3gov://bucket/x/'", "Statement executed successfully."},
        });
    }

    @Test
    public void whatTheLocationOtherwiseLacksIsRefusedFirst() {
        assertCells(new String[][] {
            {"CREATE STAGE sg4 URL='s3gov://'",
                "REFUSED Bucket name '' in the stage location is not supported. Valid bucket names must consist of "
                + "lowercase letters, digits, hyphens '-', and periods '.'."},
            {"CREATE STAGE sg7 URL='s3gov:/bucket/'", "REFUSED SQL compilation error: | invalid URL: s3gov:/bucket/"},
            {"CREATE STAGE gs4 URL='s3gov://bucket/' FILE_FORMAT=(TYPE=NOSUCH)",
                "REFUSED SQL compilation error: | invalid value [NOSUCH] for parameter 'TYPE'"},
            {"CREATE STAGE gs6 URL='s3gov://bucket/' ENCRYPTION=(TYPE='NOSUCH')",
                "REFUSED SQL compilation error: | invalid value [NOSUCH] for parameter 'TYPE'"},
            {"CREATE STAGE gs18 URL='s3gov://bucket/' ENDPOINT='x.example.com'",
                "REFUSED SQL compilation error: | Endpoint cannot be used with storage type S3GOV."},
        });
    }

    @Test
    public void aBlockRefusesTheStageWhenItRuns() {
        assertCells(new String[][] {
            {"EXECUTE IMMEDIATE $$BEGIN IF (FALSE) THEN CREATE STAGE sg9 URL='s3gov://bucket/'; END IF; "
                + "RETURN 'ok'; END$$", "ok"},
            {"EXECUTE IMMEDIATE $$BEGIN CREATE STAGE gs2 URL='s3gov://bucket/'; RETURN 'ok'; EXCEPTION WHEN OTHER "
                + "THEN RETURN SQLCODE || ' ' || SQLERRM; END$$",
                "98905 SQL compilation error: on non-Government deployments, using an S3GOV storage location is not "
                + "allowed."},
        });
    }
}
