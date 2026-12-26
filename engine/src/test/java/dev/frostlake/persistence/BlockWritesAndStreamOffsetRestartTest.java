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
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a block wrote, and a table's changes from a stream's offset, read alike after a restart from the log. */
public class BlockWritesAndStreamOffsetRestartTest {

    @TempDir
    private Path directory;

    private DatabaseEngine open() throws Exception {
        Files.createDirectories(directory.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, directory.resolve("wal.log").toString());
        final DatabaseEngine engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE IF NOT EXISTS d");
        engine.execute("USE SCHEMA d.public");
        return engine;
    }

    private static String rows(final DatabaseEngine engine, final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.append(row.getValues());
        }
        return out.toString();
    }

    @Test
    public void readsAlikeAfterTheReplay() throws Exception {
        final String log = "SELECT m FROM log ORDER BY m";
        final String changes = "SELECT a, b, METADATA$ACTION FROM t CHANGES(INFORMATION => DEFAULT) AT(STREAM => 'st') "
            + "ORDER BY a, b";
        final String logged = "[100051][after 1][after 2][in 1][in 2]";
        final String changed = "[1, 1, DELETE][1, 5, INSERT][2, 2, DELETE][3, 3, INSERT]";
        final DatabaseEngine engine = open();
        try {
            engine.execute("CREATE TABLE log (m VARCHAR)");
            engine.execute("CREATE TABLE t (a INT, b INT)");
            engine.execute("INSERT INTO t VALUES (1, 1), (2, 2)");
            engine.execute("CREATE STREAM st ON TABLE t APPEND_ONLY = TRUE");
            engine.execute("CREATE PROCEDURE failing() RETURNS INT LANGUAGE SQL AS 'BEGIN FOR i IN 1 TO 2 DO INSERT INTO t "
                + "VALUES (3, 3); SELECT 1/0; END FOR; RETURN 1; END'");
            engine.execute("BEGIN CALL failing(); FOR j IN 1 TO 2 DO BEGIN LET y := 'in ' || j; INSERT INTO log VALUES "
                + "(:y); y := 'after ' || j; INSERT INTO log VALUES (:y); END; END FOR; EXCEPTION WHEN OTHER CONTINUE "
                + "THEN INSERT INTO log VALUES (:SQLCODE); END");
            engine.execute("UPDATE t SET b = 5 WHERE a = 1");
            engine.execute("DELETE FROM t WHERE a = 2");
            assertEquals(logged, rows(engine, log));
            assertEquals(changed, rows(engine, changes));
        } finally {
            engine.shutdown();
        }
        final DatabaseEngine recovered = open();
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            assertEquals(logged, rows(recovered, log));
            assertEquals(changed, rows(recovered, changes));
        } finally {
            recovered.shutdown();
        }
    }
}
