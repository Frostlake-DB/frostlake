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
package dev.frostlake.security;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.query.MeasuredCellsTestSupport;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * GRANT … TO SHARE and REVOKE … FROM SHARE, as documented: what a share holds is listed by SHOW GRANTS, DESCRIBE
 * SHARE and SHOW SHARES, follows its objects, and comes back after a restart.
 */
public class GrantToShareTest extends MeasuredCellsTestSupport {

    private static final String DONE = "Statement executed successfully.";
    private static final String REFUSED = "REFUSED SQL compilation error: | ";
    private static final String OF_SHARE = " ->> SELECT \"privilege\", \"granted_on\", \"name\", \"granted_to\","
        + " \"grantee_name\", \"grant_option\", \"granted_by\" FROM $1 WHERE \"granted_to\" = 'SHARE' ORDER BY 3, 1";
    private static final String HELD = "SHOW GRANTS TO SHARE sg_s" + OF_SHARE;
    private static final String DESCRIBED = "DESCRIBE SHARE sg_s ->> SELECT \"kind\", \"name\" FROM $1";

    @TempDir
    private Path directory;

    @BeforeEach
    public void aShareAndADatabase() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the account's shares are not altered");
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("CREATE SHARE sg_s");
        engine.execute("CREATE DATABASE sg_db");
        engine.execute("CREATE TABLE sg_db.public.t (a INT)");
        engine.execute("CREATE TABLE sg_db.public.\"t two\" (a INT)");
        engine.execute("CREATE SECURE VIEW sg_db.public.sv AS SELECT a FROM sg_db.public.t");
        engine.execute("CREATE VIEW sg_db.public.v AS SELECT a FROM sg_db.public.t");
    }

    @AfterEach
    public void dropThem() {
        if (!isLiveSnowflake()) {
            engine.execute("USE ROLE ACCOUNTADMIN");
            engine.execute("DROP SHARE IF EXISTS sg_s");
            engine.execute("DROP DATABASE IF EXISTS sg_db");
            engine.execute("DROP DATABASE IF EXISTS sg_other");
        }
    }

    @Test
    public void whatAShareHoldsIsListed() {
        assertAnswer(DONE, "GRANT USAGE ON DATABASE sg_db TO SHARE sg_s");
        assertAnswer(DONE, "GRANT USAGE ON SCHEMA sg_db.public TO SHARE sg_s");
        assertAnswer(DONE, "GRANT SELECT ON TABLE sg_db.public.\"t two\" TO SHARE sg_s");
        assertAnswer(DONE, "GRANT SELECT ON VIEW sg_db.public.sv TO SHARE sg_s");
        assertEngineAnswer("USAGE|DATABASE|SG_DB|SHARE|ABC12345.SG_S|false|ACCOUNTADMIN ;; "
            + "SELECT|TABLE|SG_DB.PUBLIC.\"t two\"|SHARE|ABC12345.SG_S|false|ACCOUNTADMIN ;; "
            + "SELECT|VIEW|SG_DB.PUBLIC.SV|SHARE|ABC12345.SG_S|false|ACCOUNTADMIN ;; "
            + "USAGE|SCHEMA|SG_DB.PUBLIC|SHARE|ABC12345.SG_S|false|ACCOUNTADMIN",
            HELD.replace("ORDER BY 3, 1", "ORDER BY IFF(\"granted_on\" = 'SCHEMA', 1, 0), 3, 1"));
        assertEngineAnswer("SELECT|VIEW|SG_DB.PUBLIC.SV|SHARE|ABC12345.SG_S|false|ACCOUNTADMIN",
            "SHOW GRANTS ON VIEW sg_db.public.sv" + OF_SHARE);
        assertEngineAnswer("DATABASE|SG_DB ;; SCHEMA|SG_DB.PUBLIC ;; TABLE|SG_DB.PUBLIC.\"t two\" ;; "
            + "VIEW|SG_DB.PUBLIC.SV", DESCRIBED);
        assertEngineAnswer("SG_S|SG_DB|true", "SHOW SHARES LIKE 'SG_S' ->> SELECT \"name\", \"database_name\","
            + " \"secure_objects_only\" FROM $1");
        assertEngineAnswer("OUTBOUND|SG_S|SG_DB|ACCOUNTADMIN|true", "SELECT kind, name, database_name, owner,"
            + " secure_objects_only FROM sg_db.information_schema.shares WHERE name = 'SG_S'");
        assertEngineAnswer("", "SHOW GRANTS OF SHARE sg_s");
        assertAnswer("Statement executed successfully. 1 objects affected.",
            "REVOKE SELECT ON VIEW sg_db.public.sv FROM SHARE sg_s");
        assertAnswer("Statement executed successfully. 0 objects affected.",
            "REVOKE SELECT ON VIEW sg_db.public.sv FROM SHARE sg_s");
        assertEngineAnswer("DATABASE|SG_DB ;; SCHEMA|SG_DB.PUBLIC ;; TABLE|SG_DB.PUBLIC.\"t two\"", DESCRIBED);
    }

    @Test
    public void aBulkGrantReachesASchemasTables() {
        engine.execute("CREATE ICEBERG TABLE sg_db.public.ice (a INT)");
        engine.execute("GRANT USAGE ON DATABASE sg_db TO SHARE sg_s");
        assertAnswer("Statement executed successfully. 1 objects affected.",
            "GRANT SELECT ON ALL ICEBERG TABLES IN SCHEMA sg_db.public TO SHARE sg_s");
        assertAnswer("Statement executed successfully. 3 objects affected.",
            "GRANT SELECT ON ALL TABLES IN SCHEMA sg_db.public TO SHARE sg_s");
        assertAnswer("Statement executed successfully. 0 objects affected.",
            "GRANT SELECT ON ALL EXTERNAL TABLES IN SCHEMA sg_db.public TO SHARE sg_s");
        assertAnswer("Statement executed successfully. 0 objects affected.",
            "GRANT SELECT ON ALL DYNAMIC TABLES IN SCHEMA sg_db.public TO SHARE sg_s");
        assertAnswer(DONE, "GRANT SELECT ON ICEBERG TABLE sg_db.public.ice TO SHARE sg_s");
        assertAnswer("Statement executed successfully. 3 objects affected.",
            "REVOKE SELECT ON ALL TABLES IN SCHEMA sg_db.public FROM SHARE sg_s");
        assertEngineAnswer("DATABASE|SG_DB", DESCRIBED);
        assertAnswer(REFUSED + "Privileges on all views of a schema cannot be granted to share SG_S: it was not"
            + " created with SECURE_OBJECTS_ONLY = FALSE.",
            "GRANT SELECT ON ALL VIEWS IN SCHEMA sg_db.public TO SHARE sg_s");
        assertAnswer(REFUSED + "Privileges on all SEQUENCE objects of a schema cannot be granted to a share.",
            "GRANT USAGE ON ALL SEQUENCES IN SCHEMA sg_db.public TO SHARE sg_s");
        assertAnswer(REFUSED + "A share is granted privileges on all objects of a kind in one schema, not in a"
            + " database.", "GRANT SELECT ON ALL TABLES IN DATABASE sg_db TO SHARE sg_s");
    }

    @Test
    public void aShareTakesSecureObjectsUnlessItSaysNot() {
        engine.execute("CREATE FUNCTION sg_db.public.f(x INT) RETURNS INT AS 'x'");
        engine.execute("CREATE SECURE FUNCTION sg_db.public.sf(x INT) RETURNS INT AS 'x'");
        engine.execute("GRANT USAGE ON DATABASE sg_db TO SHARE sg_s");
        final String notSecure = REFUSED + "Non-secure object can only be granted to shares with"
            + " \"secure_objects_only\" property set to false.";
        assertAnswer(notSecure, "GRANT SELECT ON VIEW sg_db.public.v TO SHARE sg_s");
        assertAnswer(notSecure, "GRANT USAGE ON FUNCTION sg_db.public.f(INT) TO SHARE sg_s");
        assertAnswer(DONE, "GRANT USAGE ON FUNCTION sg_db.public.sf(INT) TO SHARE sg_s");
        assertEngineAnswer("DATABASE|SG_DB ;; FUNCTION|SG_DB.PUBLIC.SF(NUMBER)", DESCRIBED);
        assertAnswer("Share SG_S successfully created.", "CREATE OR REPLACE SHARE sg_s SECURE_OBJECTS_ONLY = FALSE");
        assertEngineAnswer("", DESCRIBED);
        engine.execute("GRANT USAGE ON DATABASE sg_db TO SHARE sg_s");
        assertAnswer(DONE, "GRANT SELECT ON VIEW sg_db.public.v TO SHARE sg_s");
        assertAnswer("Statement executed successfully. 2 objects affected.",
            "GRANT SELECT ON ALL VIEWS IN SCHEMA sg_db.public TO SHARE sg_s");
        assertAnswer("Statement executed successfully. 2 objects affected.",
            "REVOKE SELECT ON ALL VIEWS IN SCHEMA sg_db.public FROM SHARE sg_s");
        assertEngineAnswer("SG_S|false", "SHOW SHARES LIKE 'SG_S' ->> SELECT \"name\", \"secure_objects_only\" FROM $1");
    }

    @Test
    public void aShareSharesOneDatabaseAndRefersToOthers() {
        engine.execute("CREATE DATABASE sg_other");
        assertAnswer(REFUSED + "USAGE on database SG_DB is granted to share SG_S before privileges on its objects.",
            "GRANT USAGE ON SCHEMA sg_db.public TO SHARE sg_s");
        engine.execute("GRANT USAGE ON DATABASE sg_db TO SHARE sg_s");
        assertAnswer(REFUSED + "Share SG_S already shares database SG_DB: a share holds USAGE on one database.",
            "GRANT USAGE ON DATABASE sg_other TO SHARE sg_s");
        assertAnswer(REFUSED + "Share SG_S already shares database SG_DB: a share holds USAGE on one database.",
            "GRANT USAGE ON SCHEMA sg_other.public TO SHARE sg_s");
        assertAnswer(DONE, "GRANT REFERENCE_USAGE ON DATABASE sg_other TO SHARE sg_s");
        assertAnswer(DONE, "GRANT USAGE, REFERENCE_USAGE ON DATABASE sg_db TO SHARE sg_s");
        assertEngineAnswer("USAGE|DATABASE|SG_DB|SHARE|ABC12345.SG_S|false|ACCOUNTADMIN", HELD);
        assertEngineAnswer("", "SHOW GRANTS ON DATABASE sg_other" + OF_SHARE);
        assertEngineAnswer("DATABASE|SG_DB", DESCRIBED);
        assertAnswer("Statement executed successfully. 1 objects affected.",
            "REVOKE REFERENCE_USAGE ON DATABASE sg_other FROM SHARE sg_s");
        engine.execute("DROP DATABASE sg_db");
        assertEngineAnswer("", DESCRIBED);
        assertAnswer(DONE, "GRANT USAGE ON DATABASE sg_other TO SHARE sg_s");
        assertEngineAnswer("DATABASE|SG_OTHER", DESCRIBED);
    }

    @Test
    public void whatAShareDoesNotHoldIsRefused() {
        engine.execute("GRANT USAGE ON DATABASE sg_db TO SHARE sg_s");
        assertAnswer(REFUSED + "Privilege 'INSERT' on an object of type 'TABLE' cannot be granted to a share.",
            "GRANT INSERT ON TABLE sg_db.public.t TO SHARE sg_s");
        assertAnswer(REFUSED + "Privilege 'ALL' on an object of type 'TABLE' cannot be granted to a share.",
            "GRANT ALL ON TABLE sg_db.public.t TO SHARE sg_s");
        assertAnswer(REFUSED + "A share takes no privilege with the grant option.",
            "GRANT SELECT ON TABLE sg_db.public.t TO SHARE sg_s WITH GRANT OPTION");
        assertAnswer(REFUSED + "syntax error line 1 at position 6 unexpected 'NO_SUCH'.",
            "GRANT NO_SUCH ON DATABASE sg_db TO SHARE sg_s");
        assertAnswer(REFUSED + "Share '\"<ACCOUNT>.SG_NONE\"' does not exist or not authorized. Your primary role"
            + " <ROLE> must have at least one privilege granted on SHARE \"<ACCOUNT>.SG_NONE\".",
            "REVOKE USAGE ON DATABASE sg_db FROM SHARE sg_none");
        assertAnswer(REFUSED + "Privilege 'REFERENCE USAGE' cannot be granted to a role.",
            "GRANT REFERENCE_USAGE ON DATABASE sg_db TO ROLE PUBLIC");
        engine.execute("CREATE ROLE IF NOT EXISTS sg_r");
        engine.execute("GRANT ROLE sg_r TO ROLE ACCOUNTADMIN");
        engine.execute("USE SECONDARY ROLES NONE");
        engine.execute("USE ROLE sg_r");
        assertAnswer("REFUSED SQL access control error: | Insufficient privileges to operate on share 'SG_S'. Your"
            + " primary role <ROLE> must have OWNERSHIP granted on SHARE SG_S.",
            "GRANT SELECT ON ALL TABLES IN SCHEMA sg_db.public TO SHARE sg_s");
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("DROP ROLE sg_r");
    }

    @Test
    public void aDatabaseRoleIsSharedWithoutFutureGrants() {
        engine.execute("CREATE DATABASE ROLE sg_db.dr");
        engine.execute("GRANT USAGE ON DATABASE sg_db TO SHARE sg_s");
        assertAnswer(DONE, "GRANT DATABASE ROLE sg_db.dr TO SHARE sg_s");
        assertEngineAnswer("SG_DB.DR|SHARE|ABC12345.SG_S|ACCOUNTADMIN", "SHOW GRANTS OF DATABASE ROLE sg_db.dr ->>"
            + " SELECT \"role\", \"granted_to\", \"grantee_name\", \"granted_by\" FROM $1");
        assertAnswer(REFUSED + "Cannot grant future grants to a database role that is granted to a share.",
            "GRANT SELECT ON FUTURE TABLES IN SCHEMA sg_db.public TO DATABASE ROLE sg_db.dr");
        assertAnswer(DONE, "REVOKE DATABASE ROLE sg_db.dr FROM SHARE sg_s");
        assertAnswer(DONE, "GRANT SELECT ON FUTURE TABLES IN SCHEMA sg_db.public TO DATABASE ROLE sg_db.dr");
        assertAnswer(REFUSED + "Cannot share a database role with future grants to it.",
            "GRANT DATABASE ROLE sg_db.dr TO SHARE sg_s");
    }

    @Test
    public void aGrantFollowsItsObjectAndAShareOfARolesNameIsAnother() {
        engine.execute("GRANT USAGE ON DATABASE sg_db TO SHARE sg_s");
        engine.execute("GRANT SELECT ON TABLE sg_db.public.t TO SHARE sg_s");
        engine.execute("ALTER TABLE sg_db.public.t RENAME TO sg_db.public.t_new");
        assertEngineAnswer("DATABASE|SG_DB ;; TABLE|SG_DB.PUBLIC.T_NEW", DESCRIBED);
        engine.execute("DROP TABLE sg_db.public.t_new");
        assertEngineAnswer("DATABASE|SG_DB", DESCRIBED);
        engine.execute("CREATE SHARE sysadmin");
        assertEngineAnswer("", "SHOW GRANTS TO SHARE sysadmin" + OF_SHARE);
        engine.execute("DROP SHARE sysadmin");
    }

    @Test
    public void createOrAlterTagsAndTheListedAccounts() {
        engine.execute("CREATE TAG sg_db.public.sg_tag");
        assertAnswer(DONE, "ALTER SHARE sg_s SET TAG sg_db.public.sg_tag = 'v1'");
        assertAnswer(DONE, "ALTER SHARE sg_s UNSET TAG sg_db.public.sg_tag");
        assertAnswer(DONE, "ALTER SHARE sg_s ADD ACCOUNT = o.a1, o.a2, o.a3, o.a4");
        assertAnswer(DONE, "CREATE OR ALTER SHARE sg_s COMMENT = 'altered'");
        assertEngineAnswer("O.A1,O.A2,O.A3,... (4 TOTAL)|altered",
            "SHOW SHARES LIKE 'SG_S' ->> SELECT \"to\", \"comment\" FROM $1");
        assertAnswer("Share SG_S2 successfully created.", "CREATE OR ALTER SHARE sg_s2");
        engine.execute("DROP SHARE sg_s2");
    }

    @Test
    public void theyComeBackFromASnapshotAndFromTheLog() throws Exception {
        for (final String wal : new String[] {"false", "true"}) {
            final Path data = directory.resolve("wal-" + wal);
            Files.createDirectories(data.resolve("stages"));
            final DatabaseEngine first = open(data, wal);
            first.execute("CREATE DATABASE sg_db");
            first.execute("CREATE DATABASE ROLE sg_db.dr");
            first.execute("CREATE VIEW sg_db.public.v AS SELECT 1 AS a");
            first.execute("CREATE SHARE sg_kept SECURE_OBJECTS_ONLY = FALSE");
            first.execute("GRANT USAGE ON DATABASE sg_db TO SHARE sg_kept");
            first.execute("GRANT SELECT ON VIEW sg_db.public.v TO SHARE sg_kept");
            first.execute("GRANT DATABASE ROLE sg_db.dr TO SHARE sg_kept");
            final String described = rows(first, "DESCRIBE SHARE sg_kept");
            final String held = rows(first, "SHOW GRANTS TO SHARE sg_kept");
            final String listed = rows(first, "SHOW SHARES LIKE 'SG_KEPT'");
            first.shutdown();
            final DatabaseEngine second = open(data, wal);
            try {
                assertEquals(described, rows(second, "DESCRIBE SHARE sg_kept"), "wal " + wal);
                assertEquals(held, rows(second, "SHOW GRANTS TO SHARE sg_kept"), "wal " + wal);
                assertEquals(listed, rows(second, "SHOW SHARES LIKE 'SG_KEPT'"), "wal " + wal);
                assertEquals(3, second.execute("SHOW GRANTS TO SHARE sg_kept").getResultSets().get(0).getRows()
                    .size(), "wal " + wal);
            } finally {
                second.shutdown();
            }
        }
    }

    private static DatabaseEngine open(final Path data, final String wal) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, wal);
        return new DatabaseEngine(config);
    }

    private static String rows(final DatabaseEngine engine, final String sql) {
        final StringBuilder out = new StringBuilder();
        final List<ResultSet> results = engine.execute(sql).getResultSets();
        for (final Row row : results.get(0).getRows()) {
            out.append(row.getValues()).append('\n');
        }
        return out.toString();
    }
}
