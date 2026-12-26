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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a statement and the procedure its TO_QUERY calls wrote is there once after a restart from the log. */
public class ToQueryCallWithinDmlRestartTest {

    private static final String CONTENTS = "SELECT (SELECT LISTAGG(a, ',') WITHIN GROUP (ORDER BY a) FROM d.public.t),"
        + " (SELECT LISTAGG(a, ',') WITHIN GROUP (ORDER BY a) FROM d.public.lg)";

    @TempDir
    private Path directory;

    private DatabaseEngine open() throws Exception {
        Files.createDirectories(directory.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, directory.resolve("wal.log").toString());
        return new DatabaseEngine(config);
    }

    private static String contents(final DatabaseEngine engine) {
        return String.valueOf(engine.executeQuery(CONTENTS).getRows().get(0).getValues());
    }

    @Test
    public void bothTablesReadAlikeAfterTheReplay() throws Exception {
        final String written;
        final DatabaseEngine engine = open();
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("USE SCHEMA d.public");
            engine.execute("CREATE TABLE t (a INT)");
            engine.execute("CREATE TABLE lg (a INT)");
            for (final String[] made : new String[][] {{"plain", "INSERT INTO lg VALUES (1);"},
                {"commits", "BEGIN TRANSACTION; INSERT INTO lg VALUES (2); COMMIT;"},
                {"creates", "CREATE OR REPLACE TABLE made (a INT); INSERT INTO lg VALUES (3);"}}) {
                engine.execute("CREATE PROCEDURE " + made[0] + "() RETURNS TABLE (a INT) LANGUAGE SQL AS $$ DECLARE r"
                    + " RESULTSET; BEGIN " + made[1] + " r := (SELECT 7 AS a); RETURN TABLE(r); END $$");
                engine.execute("INSERT INTO t SELECT a FROM TABLE(TO_QUERY('CALL " + made[0] + "()'))");
            }
            assertEquals("[7,7,7, 1,2,3]", contents(engine));
            // An UPDATE and a DELETE beside the procedure's rows, and a subquery over them, call it once each.
            engine.execute("UPDATE t SET a = s.a + 1 FROM (SELECT a FROM TABLE(TO_QUERY('CALL plain()'))) s "
                + "WHERE t.a = s.a");
            engine.execute("INSERT INTO t VALUES (7)");
            engine.execute("DELETE FROM t USING TABLE(TO_QUERY('CALL plain()')) s WHERE t.a = s.a");
            engine.execute("UPDATE t SET a = 9 WHERE a - 1 IN (SELECT a FROM TABLE(TO_QUERY('CALL plain()')))");
            written = contents(engine);
            assertEquals("[9,9,9, 1,1,1,1,2,3]", written);
        } finally {
            engine.shutdown();
        }
        final DatabaseEngine recovered = open();
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            assertEquals(written, contents(recovered));
        } finally {
            recovered.shutdown();
        }
    }
}
