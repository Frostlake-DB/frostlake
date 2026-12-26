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
import static org.junit.jupiter.api.Assertions.fail;

/**
 * An engine that starts from its write-ahead log finds what a refused CREATE OR REPLACE left standing, and what one that
 * ran put in its place.
 */
public class WalRefusedReplacementTest {

    @TempDir
    private Path directory;

    private DatabaseEngine start() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, directory.resolve("engine.wal").toString());
        return new DatabaseEngine(config);
    }

    private static void refused(final DatabaseEngine engine, final String sql) {
        try {
            engine.execute(sql);
        } catch (final RuntimeException expected) {
            return;
        }
        fail(sql + " was not refused");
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
        assertEquals("1,2", rows(engine, "SELECT a FROM db.s.t ORDER BY a"));
        assertEquals("3", rows(engine, "SELECT a FROM db.kept.t"));
        assertEquals("5,6", rows(engine, "SELECT a FROM db.cloned.t ORDER BY a"));
        assertEquals("7", rows(engine, "SELECT b FROM db.s.swapped"));
    }

    @Test
    public void theObjectsARefusedReplacementKeptAreRecovered() {
        final DatabaseEngine first = start();
        first.execute("CREATE DATABASE db");
        first.execute("CREATE SCHEMA db.s");
        first.execute("CREATE TABLE db.s.t (a INT)");
        first.execute("INSERT INTO db.s.t VALUES (1)");
        refused(first, "CREATE OR REPLACE TABLE db.s.t (a NUMBER(2, 0)) AS SELECT 1000");
        first.execute("INSERT INTO db.s.t VALUES (2)");
        first.execute("CREATE SCHEMA db.kept");
        first.execute("CREATE TABLE db.kept.t (a INT)");
        first.execute("INSERT INTO db.kept.t VALUES (3)");
        refused(first, "CREATE OR REPLACE SCHEMA db.kept DATA_RETENTION_TIME_IN_DAYS = -1");
        first.execute("CREATE SCHEMA db.cloned");
        first.execute("CREATE TABLE db.cloned.t (a INT)");
        first.execute("INSERT INTO db.cloned.t VALUES (5)");
        first.execute("CREATE OR REPLACE SCHEMA db.cloned CLONE db.cloned");
        first.execute("INSERT INTO db.cloned.t VALUES (6)");
        first.execute("CREATE TABLE db.s.swapped (a INT)");
        first.execute("INSERT INTO db.s.swapped VALUES (4)");
        first.execute("CREATE OR REPLACE TABLE db.s.swapped AS SELECT a + 3 AS b FROM db.s.swapped");
        check(first);
        first.shutdown();

        final DatabaseEngine second = start();
        check(second);
        // The version each replacement put aside is there to bring back.
        second.execute("ALTER TABLE db.s.swapped RENAME TO db.s.newer");
        second.execute("UNDROP TABLE db.s.swapped");
        assertEquals("4", rows(second, "SELECT a FROM db.s.swapped"));
        second.execute("ALTER SCHEMA db.cloned RENAME TO db.newer");
        second.execute("UNDROP SCHEMA db.cloned");
        assertEquals("5", rows(second, "SELECT a FROM db.cloned.t"));
        second.shutdown();
    }
}
