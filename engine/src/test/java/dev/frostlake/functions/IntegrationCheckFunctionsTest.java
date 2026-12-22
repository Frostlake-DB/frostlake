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
 * a text that reads as a JSON object, and SYSTEM$GENERATE_SCIM_ACCESS_TOKEN a new token on each call. There is no
 * storage, catalog or identity provider behind an embedded engine, so only the answer's kind is held here, over an
 * object that exists.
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
}
