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

package dev.frostlake.http.streaming;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.persistence.WriteAheadLog;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A restart replays the batches the write-ahead log holds. The statement that loaded a batch holds none of its
 * rows, so the log keeps the rows beside the statement and the replay reads them from there: every table is, after
 * the restart, what it was before it - through a default pipe and a pipe of its own, for rows that take the table's
 * defaults and generated numbers, for a batch of several statements in one transaction with rows at fault, under
 * either way of locking writes.
 */
public class StreamingReplayTest extends StreamingEndpointTestBase {

    private boolean parallelWrites;

    @Override
    protected EngineConfig config() {
        final EngineConfig config = super.config();
        final Path data = work.resolve("data");
        try {
            // The directory's stages exist before the engine first starts on it, so it adopts no other.
            Files.createDirectories(data.resolve("stages"));
        } catch (final IOException failed) {
            throw new UncheckedIOException(failed);
        }
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return config;
    }

    @Test
    public void theBatchesOfTheLogAreThereAgainAfterARestart() throws Exception {
        streamRestartAndCompare();
    }

    @Test
    public void theBatchesOfTheLogAreThereAgainAfterARestartWhereWritesRunInParallel() throws Exception {
        stopServer();
        parallelWrites = true;
        startServer();
        streamRestartAndCompare();
    }

    private void streamRestartAndCompare() throws Exception {
        sql("""
            CREATE OR REPLACE TABLE SDB.PUBLIC.RD (ID NUMBER(10,0) NOT NULL, NAME VARCHAR(20), V VARIANT,
                AT TIMESTAMP_NTZ, SEQ NUMBER AUTOINCREMENT START 100 INCREMENT 10, NOTE VARCHAR DEFAULT 'dflt',
                LOADED TIMESTAMP_LTZ DEFAULT CURRENT_TIMESTAMP())""",
            "CREATE OR REPLACE TABLE SDB.PUBLIC.RN (ID NUMBER, AT TIMESTAMP_NTZ, NAME VARCHAR, RAW VARIANT)",
            """
            CREATE OR REPLACE PIPE SDB.PUBLIC.RP AS COPY INTO SDB.PUBLIC.RN (ID, AT, NAME, RAW)
              FROM (SELECT $1:id::NUMBER, $1:"at"::TIMESTAMP_NTZ, UPPER($1:name::VARCHAR), $1
                      FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))""",
            "CREATE OR REPLACE STREAM SDB.PUBLIC.RS ON TABLE SDB.PUBLIC.RD");

        String token = open("RD-STREAMING", "C");
        token = append("RD-STREAMING", "C", token, "1",
            "{\"id\":1,\"name\":\"it's\",\"v\":{\"k\":[1,2.50,\"x\",null],\"e\":1e3},\"at\":\"2026-01-02T03:04:05.123\"}",
            "{\"id\":2,\"note\":\"own\",\"seq\":7}",
            "{\"name\":\"no id\"}",
            "{\"id\":3,\"name\":\"this name is far too long for the column\"}",
            "{\"id\":4,\"v\":\"text \\\\ with \\\" marks\\nand a line\"}");
        // A batch of several statements, loaded in one transaction, with rows at fault in two of them.
        final int rows = 2 * StreamingLoader.STATEMENT_ROWS + 300;
        final String[] batch = new String[rows];
        for (int i = 0; i < rows; i++) {
            final boolean bad = i == 3 || i == StreamingLoader.STATEMENT_ROWS + 9;
            batch[i] = "{\"id\":" + (bad ? "\"bad\"" : String.valueOf(1000 + i)) + ",\"name\":\"n" + i + "\"}";
        }
        append("RD-STREAMING", "C", token, "2", batch);

        String named = open("RP", "C");
        named = append("RP", "C", named, "1",
            "{\"id\":1,\"at\":\"2026-01-02T03:04:05\",\"name\":\"a\",\"extra\":[1,{\"deep\":true}]}",
            "{\"id\":2,\"at\":\"2026-02-03 04:05:06.789\",\"name\":\"b\"}",
            "{\"id\":\"three\",\"name\":\"c\"}");
        append("RP", "C", named, "2", "{\"id\":4,\"name\":\"d\"}");

        final String defaultTable = "SELECT ID, NAME, TO_JSON(V), TYPEOF(V:e), AT::VARCHAR, SEQ, NOTE, LOADED::VARCHAR"
            + " FROM SDB.PUBLIC.RD ORDER BY ID";
        final String namedTable = "SELECT ID, AT::VARCHAR, NAME, TO_JSON(RAW) FROM SDB.PUBLIC.RN ORDER BY ID";
        final String stream = "SELECT COUNT(*), MIN(ID), MAX(ID) FROM SDB.PUBLIC.RS WHERE METADATA$ACTION = 'INSERT'";
        final List<String> defaultBefore = rows(defaultTable);
        final List<String> namedBefore = rows(namedTable);
        final List<String> streamBefore = rows(stream);
        assertEquals(3 + rows - 2, defaultBefore.size());
        assertTrue(defaultBefore.get(0).startsWith(
            "1|it's|{\"e\":1.000000000000000e+03,\"k\":[1,2.5,\"x\",null]}|DOUBLE|2026-01-02 03:04:05.123|"),
            defaultBefore.get(0));
        assertTrue(defaultBefore.get(0).contains("|dflt|"), defaultBefore.get(0));
        assertTrue(defaultBefore.get(1).startsWith("2|NULL|NULL|NULL|NULL|7|own|"), defaultBefore.get(1));
        assertEquals(Arrays.asList(
            "1|2026-01-02 03:04:05.000|A|{\"at\":\"2026-01-02T03:04:05\",\"extra\":[1,{\"deep\":true}],\"id\":1,"
                + "\"name\":\"a\"}",
            "2|2026-02-03 04:05:06.789|B|{\"at\":\"2026-02-03 04:05:06.789\",\"id\":2,\"name\":\"b\"}",
            "4|NULL|D|{\"id\":4,\"name\":\"d\"}"), namedBefore);
        assertEquals(Arrays.asList((3 + rows - 2) + "|1|" + (1000 + rows - 1)), streamBefore);

        stopServer();
        // The log holds each load as its short statement, and still holds it once the server has stopped: the
        // restart has no saved state to start from, and runs the statements again.
        final String log = new String(Files.readAllBytes(WriteAheadLog.fileOf(work.resolve("data").resolve("wal.log"))),
            StandardCharsets.ISO_8859_1);
        assertTrue(log.contains("INSERT INTO \"SDB\".\"PUBLIC\".\"RD\" (\"ID\", \"NAME\", \"V\", \"AT\") SELECT"),
            "the loads of the default pipe are logged");
        assertTrue(log.contains("FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))"), "the loads are logged");
        assertFalse(log.contains("PARSE_JSON"), "no load is logged as a statement over its rows' text");
        start();
        assertTrue(server.getEngine().getEngine().getWalReplayFailures().isEmpty(),
            String.valueOf(server.getEngine().getEngine().getWalReplayFailures()));

        assertEquals(defaultBefore, rows(defaultTable));
        assertEquals(namedBefore, rows(namedTable));
        assertEquals(streamBefore, rows(stream));
        assertEquals("2", status("RD-STREAMING", "C").path("last_committed_offset_token").asString());
        assertEquals(4L, status("RD-STREAMING", "C").path("rows_error_count").asLong());
        assertEquals(1L, status("RP", "C").path("rows_error_count").asLong());

        // A batch after the restart, and a second restart over the old and the new records.
        append("RP", "C", open("RP", "C"), "3", "{\"id\":5,\"name\":\"e\"}");
        stopServer();
        start();
        assertEquals(Arrays.asList("1", "2", "4", "5"), rows("SELECT ID FROM SDB.PUBLIC.RN ORDER BY ID"));
        assertEquals(defaultBefore, rows(defaultTable));
    }
}
