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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.query.MeasuredCellsTestSupport;
import dev.frostlake.storage.Row;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * CREATE DATABASE … FROM SHARE: the share of an account the engine does not know is declared, and the database is
 * listed with it, read-only and granted through IMPORTED PRIVILEGES.
 */
public class DatabaseFromShareTest extends MeasuredCellsTestSupport {

    private static final String DONE = "Statement executed successfully.";
    private static final String REFUSED = "REFUSED SQL compilation error: | ";
    private static final String LISTED = "SHOW DATABASES LIKE 'IMP_DB' ->> SELECT \"name\", \"origin\", \"kind\","
        + " \"comment\" FROM $1";

    @TempDir
    private Path directory;

    @BeforeEach
    public void asAccountadmin() {
        Assumptions.assumeFalse(isLiveSnowflake(), "no share reaches the account");
        engine.execute("USE ROLE ACCOUNTADMIN");
    }

    @AfterEach
    public void dropThem() {
        if (!isLiveSnowflake()) {
            engine.execute("USE ROLE ACCOUNTADMIN");
            engine.execute("DROP DATABASE IF EXISTS imp_db");
            engine.execute("DROP SHARE IF EXISTS imp_own");
        }
    }

    @Test
    public void itIsListedWithItsShareAndHoldsNoSchema() {
        assertAnswer("Database IMP_DB successfully created.",
            "CREATE DATABASE imp_db FROM SHARE provider_org.provider_acc.sales COMMENT = 'c'");
        assertEngineAnswer("IMP_DB|PROVIDER_ORG.PROVIDER_ACC.SALES|IMPORTED DATABASE|c", LISTED);
        assertEngineAnswer("INFORMATION_SCHEMA", "SHOW SCHEMAS IN DATABASE imp_db ->> SELECT \"name\" FROM $1");
        assertAnswer(DONE, "ALTER DATABASE imp_db SET COMMENT = 'd'");
        assertEngineAnswer("IMP_DB|PROVIDER_ORG.PROVIDER_ACC.SALES|IMPORTED DATABASE|d", LISTED);
        assertAnswer("IMP_DB successfully dropped.", "DROP DATABASE imp_db");
        assertAnswer("Database IMP_DB successfully created.", "CREATE DATABASE imp_db FROM SHARE ab12345.sales");
        assertEngineAnswer("IMP_DB|AB12345.SALES|IMPORTED DATABASE|", LISTED);
    }

    @Test
    public void nothingIsWrittenInIt() {
        engine.execute("CREATE DATABASE imp_db FROM SHARE provider_org.provider_acc.sales");
        assertAnswer("REFUSED Database 'IMP_DB' is read-only", "CREATE SCHEMA imp_db.s");
        assertEngineAnswer("INFORMATION_SCHEMA", "SHOW SCHEMAS IN DATABASE imp_db ->> SELECT \"name\" FROM $1");
    }

    @Test
    public void onlyImportedPrivilegesAreGrantedOnIt() {
        engine.execute("CREATE DATABASE imp_db FROM SHARE provider_org.provider_acc.sales");
        final String individual = REFUSED + "Granting individual privileges on imported databases is not allowed."
            + " Use 'GRANT IMPORTED PRIVILEGES' instead.";
        assertAnswer(individual, "GRANT USAGE ON DATABASE imp_db TO ROLE PUBLIC");
        assertAnswer(DONE, "GRANT IMPORTED PRIVILEGES ON DATABASE imp_db TO ROLE PUBLIC");
        assertEngineAnswer("USAGE|PUBLIC", "SHOW GRANTS ON DATABASE imp_db ->> SELECT \"privilege\","
            + " \"grantee_name\" FROM $1 WHERE \"privilege\" <> 'OWNERSHIP'");
        assertAnswer(individual, "REVOKE USAGE ON DATABASE imp_db FROM ROLE PUBLIC");
        assertAnswer("Statement executed successfully. 1 objects affected.",
            "REVOKE IMPORTED PRIVILEGES ON DATABASE imp_db FROM ROLE PUBLIC");
        assertEngineAnswer("", "SHOW GRANTS ON DATABASE imp_db ->> SELECT \"privilege\", \"grantee_name\" FROM $1"
            + " WHERE \"privilege\" <> 'OWNERSHIP'");
    }

    @Test
    public void aShareThatCannotBeReadIsRefused() {
        engine.execute("CREATE SHARE imp_own");
        assertAnswer(REFUSED + "A database cannot be created from a share of the same account.",
            "CREATE DATABASE imp_db FROM SHARE abcorg.abc12345.imp_own");
        assertAnswer(REFUSED + "Share 'IMP_OWN' is named with the account that provides it.",
            "CREATE DATABASE imp_db FROM SHARE imp_own");
        assertEngineAnswer("", LISTED);
    }

    @Test
    public void anUnknownAccountIsRefusedWhereTheEngineIsToldTo() {
        final EngineConfig config = new EngineConfig();
        config.setProperty("replication.unknownAccounts", "refuse");
        final DatabaseEngine strict = new DatabaseEngine(config);
        try {
            strict.execute("USE ROLE ACCOUNTADMIN");
            final RuntimeException refused = assertThrows(RuntimeException.class,
                new Executable() {
                    @Override
                    public void execute() {
                        strict.execute("CREATE DATABASE imp_db FROM SHARE provider_org.provider_acc.sales");
                    }
                });
            assertEquals(true, refused.getMessage().contains("PROVIDER_ACC"), refused.getMessage());
        } finally {
            strict.shutdown();
        }
    }

    @Test
    public void itComesBackFromASnapshotAndFromTheLog() throws Exception {
        for (final String wal : new String[] {"false", "true"}) {
            final Path data = directory.resolve("wal-" + wal);
            Files.createDirectories(data.resolve("stages"));
            final DatabaseEngine first = open(data, wal);
            first.execute("USE ROLE ACCOUNTADMIN");
            first.execute("CREATE DATABASE imp_db FROM SHARE provider_org.provider_acc.sales COMMENT = 'c'");
            first.execute("GRANT IMPORTED PRIVILEGES ON DATABASE imp_db TO ROLE PUBLIC");
            first.shutdown();
            final DatabaseEngine second = open(data, wal);
            try {
                final Row row = second.execute(LISTED).getResultSets().get(0).getRows().get(0);
                assertEquals("[IMP_DB, PROVIDER_ORG.PROVIDER_ACC.SALES, IMPORTED DATABASE, c]",
                    String.valueOf(row.getValues()), "wal " + wal);
                assertEquals(1, second.execute("SHOW GRANTS ON DATABASE imp_db ->> SELECT 1 FROM $1"
                    + " WHERE \"privilege\" = 'USAGE'").getResultSets().get(0).getRows().size(), "wal " + wal);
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
}
