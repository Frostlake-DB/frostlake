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
package dev.frostlake.metastore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

/**
 * The query history lists a statement without the secret it sets, as the account lists it: five faces between
 * the literal's first and last character whatever its length, in the statements that set a secret, a user's
 * password, a stage's credentials and encryption and an integration's client, and nowhere else (live-verified,
 * but for the statement EXECUTE IMMEDIATE runs from a literal, which the account masks leaving the literal's
 * last character and is masked whole here).
 */
public class SecretLiteralMaskTest {

    private static final String F = "☺☺☺☺☺";

    private static void assertListed(final String listed, final String written) {
        assertEquals(listed, SecretLiteralMask.of(written));
    }

    private static void assertAsWritten(final String written) {
        assertSame(written, SecretLiteralMask.of(written));
    }

    @Test
    public void aSecretsValueIsMasked() {
        assertListed("CREATE SECRET S1 TYPE = GENERIC_STRING SECRET_STRING = '" + F + "'",
            "CREATE SECRET S1 TYPE = GENERIC_STRING SECRET_STRING = 'plainvalue1'");
        assertListed("CREATE SECRET S2 TYPE = PASSWORD USERNAME = 'someuser' PASSWORD = '" + F + "'",
            "CREATE SECRET S2 TYPE = PASSWORD USERNAME = 'someuser' PASSWORD = 'plainvalue2'");
        assertListed("CREATE SECRET C20 TYPE = PASSWORD PASSWORD = '" + F + "' USERNAME = 'plainC27'",
            "CREATE SECRET C20 TYPE = PASSWORD PASSWORD = 'plainC26' USERNAME = 'plainC27'");
        assertListed("ALTER SECRET S1 SET SECRET_STRING = '" + F + "'",
            "ALTER SECRET S1 SET SECRET_STRING = 'plainvalue3'");
        assertListed("CREATE SECRET B1 TYPE = OAUTH2 API_AUTHENTICATION = NOINT OAUTH_REFRESH_TOKEN = '" + F
            + "' OAUTH_REFRESH_TOKEN_EXPIRY_TIME = '2030-01-01 00:00:00'",
            "CREATE SECRET B1 TYPE = OAUTH2 API_AUTHENTICATION = NOINT OAUTH_REFRESH_TOKEN = 'plainB1'"
            + " OAUTH_REFRESH_TOKEN_EXPIRY_TIME = '2030-01-01 00:00:00'");
        assertListed("CREATE SECRET C7 TYPE = GENERIC_STRING SECRET_STRING = '" + F + "' COMMENT = 'plainC9'",
            "CREATE SECRET C7 TYPE = GENERIC_STRING SECRET_STRING = 'plainC8' COMMENT = 'plainC9'");
    }

    @Test
    public void theMaskIsOfOneLengthAndAnEmptyLiteralIsKept() {
        assertListed("CREATE SECRET C11 TYPE = GENERIC_STRING SECRET_STRING = '" + F + "'",
            "CREATE SECRET C11 TYPE = GENERIC_STRING SECRET_STRING = 'p'");
        assertListed("CREATE SECRET C13 TYPE = GENERIC_STRING SECRET_STRING = '" + F + "'",
            "CREATE SECRET C13 TYPE = GENERIC_STRING SECRET_STRING = 'it''s plainC13'");
        assertAsWritten("CREATE SECRET C10 TYPE = GENERIC_STRING SECRET_STRING = ''");
        assertListed("CREATE SECRET C1 TYPE=GENERIC_STRING SECRET_STRING = $" + F + "$",
            "CREATE SECRET C1 TYPE=GENERIC_STRING SECRET_STRING = $$plainC1$$");
    }

    @Test
    public void aUsersPasswordIsMasked() {
        assertListed("ALTER USER NO_SUCH_USER_ZZ9 SET PASSWORD = '" + F + "' MUST_CHANGE_PASSWORD = TRUE"
            + " COMMENT='plainC15'",
            "ALTER USER NO_SUCH_USER_ZZ9 SET PASSWORD = 'plainC14' MUST_CHANGE_PASSWORD = TRUE COMMENT='plainC15'");
        assertListed("ALTER USER NO_SUCH_USER_ZZ9 SET PASSWORD = '" + F + "' DEFAULT_ROLE = 'plainC24' LOGIN_NAME ="
            + " 'plainC25'",
            "ALTER USER NO_SUCH_USER_ZZ9 SET PASSWORD = 'plainC23' DEFAULT_ROLE = 'plainC24' LOGIN_NAME ="
            + " 'plainC25'");
        assertAsWritten("ALTER USER NO_SUCH_USER_ZZ9 SET RSA_PUBLIC_KEY = 'plainB10' MINS_TO_UNLOCK = 1");
        assertListed("CREATE USER U PASSWORD = '" + F + "' DEFAULT_ROLE = R", "CREATE USER U PASSWORD = 'plain'"
            + " DEFAULT_ROLE = R");
    }

    @Test
    public void aStagesCredentialsAndEncryptionAreMasked() {
        assertListed("CREATE STAGE ST1 URL = 's3://some-bucket-zz/p/' CREDENTIALS = (AWS_KEY_ID = '" + F
            + "' AWS_SECRET_KEY = '" + F + "')",
            "CREATE STAGE ST1 URL = 's3://some-bucket-zz/p/' CREDENTIALS = (AWS_KEY_ID = 'plainkeyid4'"
            + " AWS_SECRET_KEY = 'plainvalue5')");
        assertListed("CREATE STAGE B2 URL = 's3://some-bucket-zz/p/' CREDENTIALS = (AWS_KEY_ID = '" + F
            + "' AWS_SECRET_KEY = '" + F + "' AWS_TOKEN = '" + F + "') ENCRYPTION = (TYPE = '" + F
            + "' MASTER_KEY = '" + F + "')",
            "CREATE STAGE B2 URL = 's3://some-bucket-zz/p/' CREDENTIALS = (AWS_KEY_ID = 'plainB2' AWS_SECRET_KEY ="
            + " 'plainB3' AWS_TOKEN = 'plainB4') ENCRYPTION = (TYPE = 'AWS_CSE' MASTER_KEY = 'plainB5')");
        assertListed("CREATE STAGE B3 URL = 's3://some-bucket-zz/p/' ENCRYPTION = (TYPE = '" + F
            + "' KMS_KEY_ID = '" + F + "') COMMENT = 'plainB7'",
            "CREATE STAGE B3 URL = 's3://some-bucket-zz/p/' ENCRYPTION = (TYPE = 'AWS_SSE_KMS' KMS_KEY_ID ="
            + " 'plainB6') COMMENT = 'plainB7'");
        assertListed("ALTER STAGE B3 SET CREDENTIALS = (AWS_KEY_ID='" + F + "' AWS_SECRET_KEY='" + F + "')",
            "ALTER STAGE B3 SET CREDENTIALS = (AWS_KEY_ID='plainC3' AWS_SECRET_KEY='plainC4')");
        assertListed("create or replace temporary stage C4 url='s3://some-bucket-zz/q/' credentials=(aws_key_id='"
            + F + "' aws_secret_key='" + F + "')",
            "create or replace temporary stage C4 url='s3://some-bucket-zz/q/' credentials=(aws_key_id='plainC5'"
            + " aws_secret_key='plainC6')");
        assertListed("CREATE STAGE ST2 URL = 'azure://acct.blob.core.windows.net/c/' CREDENTIALS ="
            + " (AZURE_SAS_TOKEN = '" + F + "')",
            "CREATE STAGE ST2 URL = 'azure://acct.blob.core.windows.net/c/' CREDENTIALS = (AZURE_SAS_TOKEN ="
            + " 'plainvalue6')");
    }

    @Test
    public void aCopysCredentialsAreMaskedAndItsFileFormatIsNot() {
        assertListed("COPY INTO C17 FROM 's3://some-bucket-zz/p/' CREDENTIALS=(AWS_KEY_ID='" + F
            + "' AWS_SECRET_KEY='" + F + "') ENCRYPTION=(MASTER_KEY='" + F + "') FILE_FORMAT=(TYPE='CSV'"
            + " FIELD_DELIMITER='plainC20')",
            "COPY INTO C17 FROM 's3://some-bucket-zz/p/' CREDENTIALS=(AWS_KEY_ID='plainC17'"
            + " AWS_SECRET_KEY='plainC18') ENCRYPTION=(MASTER_KEY='plainC19') FILE_FORMAT=(TYPE='CSV'"
            + " FIELD_DELIMITER='plainC20')");
    }

    @Test
    public void anIntegrationsClientIsMasked() {
        assertListed("CREATE SECURITY INTEGRATION B4 TYPE = API_AUTHENTICATION AUTH_TYPE = OAUTH2 OAUTH_CLIENT_ID = '"
            + F + "' OAUTH_CLIENT_SECRET = '" + F + "' ENABLED = BOGUSVALUE",
            "CREATE SECURITY INTEGRATION B4 TYPE = API_AUTHENTICATION AUTH_TYPE = OAUTH2 OAUTH_CLIENT_ID ="
            + " 'plainB8' OAUTH_CLIENT_SECRET = 'plainB9' ENABLED = BOGUSVALUE");
    }

    @Test
    public void aStatementTheParserRefusesAndOneOfSeveralAreMasked() {
        assertListed("CREATE SECRET S3 TYPE = GENERIC_STRING SECRET_STRING = '" + F + "' BOGUS",
            "CREATE SECRET S3 TYPE = GENERIC_STRING SECRET_STRING = 'plainvalue10' BOGUS");
        assertListed("CREATE SECRET C18 TYPE = GENERIC_STRING SECRET_STRING = '" + F + "'; SELECT 'plainC22'",
            "CREATE SECRET C18 TYPE = GENERIC_STRING SECRET_STRING = 'plainC21'; SELECT 'plainC22'");
    }

    @Test
    public void nothingElseIsMasked() {
        assertAsWritten("SELECT 'password = plainvalue8' AS X");
        assertAsWritten("SELECT 1 AS PASSWORD, 'plainvalue9' AS SECRET_STRING");
        assertAsWritten("SELECT COUNT(*) FROM PT WHERE PASSWORD = 'plainA1'");
        assertAsWritten("SELECT COUNT(*) FROM PT WHERE password='plainA2' AND secret_string  =  'plainA3'");
        assertAsWritten("SELECT COUNT(*) FROM PT WHERE 'plainA8' = PASSWORD OR AWS_KEY_ID = 'plainA9'");
        assertAsWritten("CREATE TABLE C2 AS SELECT PASSWORD FROM PT WHERE PASSWORD = 'plainC2'");
        assertAsWritten("CREATE VIEW C8 AS SELECT * FROM PT WHERE SECRET_STRING = 'plainC10'");
        assertAsWritten("SET PASSWORD = 'plainC16'");
        assertAsWritten("CREATE PROCEDURE B7() RETURNS INT LANGUAGE SQL AS 'BEGIN LET PASSWORD := ''plainB21'';"
            + " RETURN 1; END'");
        assertAsWritten("CREATE PROCEDURE B8() RETURNS INT LANGUAGE SQL AS $$ BEGIN ALTER SECRET S SET"
            + " SECRET_STRING = 'plainB22'; RETURN 1; END $$");
        assertAsWritten("SELECT /* PASSWORD = 'plainB23' */ 1 -- PASSWORD = 'plainB24'");
        assertAsWritten(null);
    }

    @Test
    public void theStatementExecuteImmediateRunsIsMaskedInsideItsLiteral() {
        assertListed("EXECUTE IMMEDIATE 'CREATE SECRET C12 TYPE = GENERIC_STRING SECRET_STRING = ''" + F + "'''",
            "EXECUTE IMMEDIATE 'CREATE SECRET C12 TYPE = GENERIC_STRING SECRET_STRING = ''plainC12'''");
        assertListed("EXECUTE IMMEDIATE $$ALTER SECRET S SET SECRET_STRING = '" + F + "'$$",
            "EXECUTE IMMEDIATE $$ALTER SECRET S SET SECRET_STRING = 'plain'$$");
        assertAsWritten("EXECUTE IMMEDIATE 'SELECT 1 WHERE PASSWORD = ''plain'''");
    }
}
