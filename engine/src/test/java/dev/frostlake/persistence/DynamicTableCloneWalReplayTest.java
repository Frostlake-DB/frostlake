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

import dev.frostlake.features.RefreshBesideEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A table cloned from a dynamic table, a table's comment set to NULL and a MERGE that reads its source by the names an
 * alias column list replaced are the same after a restart that replays the write-ahead log.
 */
public class DynamicTableCloneWalReplayTest {

    @TempDir
    Path dir;

    private LoggedRefreshEngines engines;

    @AfterEach
    public void tearDown() {
        if (engines != null) {
            engines.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theStatementsReplayToWhatTheyDid(final boolean parallelWrites) {
        RefreshBesideEngine.assumeRefreshesAreNotAllChecked();
        engines = new LoggedRefreshEngines(dir, parallelWrites);
        final Path data = dir.resolve("data");
        final RefreshBesideEngine engine = engines.on(data, true);
        engine.say("CREATE TABLE src (id INT, v INT) COMMENT = 'c'");
        engine.say("INSERT INTO src VALUES (1, 10), (2, 20)");
        engine.say("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = rb_wh AS SELECT id, v FROM src");
        engine.say("INSERT INTO src VALUES (3, 30)");
        assertEquals("Table TC successfully created.", engine.say("CREATE TABLE tc CLONE dt"));
        assertEquals("1", engine.say("MERGE INTO tc USING VALUES (1, 11) s (x, y) ON tc.id = s.column1 "
            + "WHEN MATCHED THEN UPDATE SET v = s.column2"));
        assertEquals("Statement executed successfully.", engine.say("ALTER TABLE src SET COMMENT = NULL"));
        assertState(engine);
        assertState(engines.recovered(data));
    }

    private static void assertState(final RefreshBesideEngine engine) {
        assertEquals("1|11 ;; 2|20", engine.say("SELECT * FROM tc ORDER BY id"));
        assertEquals("1|10 ;; 2|20", engine.say("SELECT * FROM dt ORDER BY id"));
        assertEquals("null", engine.say("SELECT comment FROM INFORMATION_SCHEMA.TABLES WHERE table_name = 'SRC'"));
    }
}
