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

package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.ResultSet;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An engine that starts from its write-ahead log finds a renamed role granted to whom it was granted, and a table where
 * its last rename put it.
 */
public class WalRenamedRoleTest {

    @TempDir
    private Path directory;

    private DatabaseEngine start() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, directory.resolve("engine.wal").toString());
        return new DatabaseEngine(config);
    }

    private static String rows(final DatabaseEngine engine, final String sql) {
        final ResultSet rows = engine.executeQuery(sql);
        final StringBuilder out = new StringBuilder();
        while (rows.next()) {
            out.append(out.length() == 0 ? "" : ",").append(rows.getValue(0));
        }
        return out.toString();
    }

    private static void check(final DatabaseEngine engine) {
        engine.execute("USE ROLE ACCOUNTADMIN");
        assertEquals("ROLE RN2,USER RN_U", rows(engine, "SHOW GRANTS OF ROLE rn9 ->> SELECT \"granted_to\" || ' ' || "
            + "\"grantee_name\" FROM $1 ORDER BY 1"));
        assertEquals("RN9", rows(engine, "SHOW TABLES LIKE 'T9' IN DATABASE db ->> SELECT \"owner\" FROM $1"));
        assertEquals("1", rows(engine, "SELECT a FROM db.\"s\".t9"));
    }

    @Test
    public void aRenamedRoleIsRecoveredWithItsGrants() {
        final DatabaseEngine first = start();
        first.execute("USE ROLE ACCOUNTADMIN");
        first.execute("CREATE DATABASE db");
        first.execute("CREATE SCHEMA db.s");
        first.execute("CREATE SCHEMA db.\"s\"");
        first.execute("CREATE TABLE db.s.t (a INT)");
        first.execute("INSERT INTO db.s.t VALUES (1)");
        first.execute("CREATE ROLE rn1");
        first.execute("CREATE ROLE rn2");
        first.execute("CREATE USER rn_u");
        first.execute("GRANT ROLE rn1 TO ROLE rn2");
        first.execute("GRANT ROLE rn1 TO USER rn_u");
        first.execute("ALTER TABLE db.s.t RENAME TO db.\"s\".t9");
        first.execute("GRANT ROLE rn2 TO ROLE ACCOUNTADMIN");
        first.execute("GRANT OWNERSHIP ON TABLE db.\"s\".t9 TO ROLE rn1");
        first.execute("ALTER ROLE rn1 RENAME TO rn9");
        check(first);
        first.shutdown();

        final DatabaseEngine second = start();
        check(second);
        second.shutdown();

        // What a restarted engine recovered it hands on to the next one.
        final DatabaseEngine third = start();
        check(third);
        third.shutdown();
    }
}
