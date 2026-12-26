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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A restart from the write-ahead log finds what a block that caught a failure left: the failed statement's rows gone. */
public class WalCaughtFailureTest {

    @TempDir
    private Path dir;

    private EngineConfig walConfig(final boolean parallelWrites) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return config;
    }

    private static String rows(final ConcurrentDatabaseEngine engine, final SessionContext session) {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery("SELECT a FROM d.PUBLIC.nn ORDER BY a", session).getRows()) {
            text.append(text.length() > 0 ? "," : "").append(row.getValue(0));
        }
        return text.toString();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theCommittedRowsAndNoneOfTheFailedStatementComeBack(final boolean parallelWrites) {
        final ConcurrentDatabaseEngine first = new ConcurrentDatabaseEngine(walConfig(parallelWrites));
        try {
            final SessionContext session = first.createSession();
            first.execute("CREATE DATABASE d", session);
            first.execute("USE d.PUBLIC", session);
            first.execute("CREATE TABLE nn (a INT NOT NULL)", session);
            first.execute("CREATE TABLE src (k INT, v INT)", session);
            first.execute("INSERT INTO src VALUES (1, 10), (2, NULL)", session);
            final String block = "BEGIN INSERT INTO nn SELECT v FROM src ORDER BY k; "
                + "EXCEPTION WHEN OTHER THEN INSERT INTO nn VALUES (%d); END";
            first.execute(String.format(block, 1), session);
            first.execute("ALTER SESSION SET AUTOCOMMIT = FALSE", session);
            first.execute("INSERT INTO nn VALUES (2)", session);
            first.execute(String.format(block, 3), session);
            first.execute("COMMIT", session);
            first.execute("INSERT INTO nn VALUES (4)", session);
            assertEquals("1,2,3,4", rows(first, session));
            first.execute("ROLLBACK", session);
        } finally {
            first.shutdown();
        }
        final ConcurrentDatabaseEngine second = new ConcurrentDatabaseEngine(walConfig(parallelWrites));
        try {
            assertEquals("1,2,3", rows(second, second.createSession()));
        } finally {
            second.shutdown();
        }
    }
}
