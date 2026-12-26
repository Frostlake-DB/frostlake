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
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a restart keeps. With the write-ahead log the rows of every committed batch are there again, and so is each
 * channel: its committed offset token, its counts, and the continuation token of its next batch. Without the log a
 * server starts with no channel.
 */
public class StreamingRestartTest extends StreamingEndpointTestBase {

    private boolean logged = true;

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
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, String.valueOf(logged));
        return config;
    }

    @Test
    public void rowsAndChannelsSurviveARestartWithTheWriteAheadLog() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.KEPT (ID NUMBER NOT NULL, NAME VARCHAR)");
        final String first = open("KEPT-STREAMING", "C");
        final String second = append("KEPT-STREAMING", "C", first, "2", "{\"id\":1,\"name\":\"a\"}",
            "{\"name\":\"no id\"}", "{\"id\":2,\"name\":\"b\"}");
        open("KEPT-STREAMING", "DROPPED");
        assertEquals(200, send("DELETE", PIPES + "KEPT-STREAMING/channels/DROPPED", null, null).statusCode());
        final JsonNode before = status("KEPT-STREAMING", "C");

        stopServer();
        start();

        assertEquals(Arrays.asList("1|a", "2|b"), rows("SELECT ID, NAME FROM SDB.PUBLIC.KEPT ORDER BY ID"));
        final JsonNode after = status("KEPT-STREAMING", "C");
        assertEquals("2", after.path("last_committed_offset_token").asString());
        assertEquals(2L, after.path("rows_inserted").asLong());
        assertEquals(3L, after.path("rows_parsed").asLong());
        assertEquals(1L, after.path("rows_error_count").asLong());
        assertEquals(before.path("last_error_message").asString(), after.path("last_error_message").asString());
        assertEquals(before.path("last_error_timestamp_ms").asLong(), after.path("last_error_timestamp_ms").asLong());
        assertEquals(before.path("created_on_ms").asLong(), after.path("created_on_ms").asLong());
        assertTrue(status("KEPT-STREAMING", "DROPPED").isMissingNode());

        // The token the server issued before it stopped is still the channel's next.
        append("KEPT-STREAMING", "C", second, "3", "{\"id\":3,\"name\":\"c\"}");
        assertRefused(409, "ERR_CHANNEL_HAS_INVALID_ROW_SEQUENCER",
            "Row sequencer in the continuation token is not the channel's next. Please reopen the channel",
            send("POST", DATA + "KEPT-STREAMING/channels/C/rows?continuationToken=" + first, NDJSON, "{\"id\":9}\n"));
        final HttpResponse<String> reopened = send("PUT", PIPES + "KEPT-STREAMING/channels/C", JSON, "{}");
        assertEquals("3", json(reopened).path("channel_status").path("last_committed_offset_token").asString());

        stopServer();
        start();
        assertEquals(Arrays.asList("3"), rows("SELECT COUNT(*) FROM SDB.PUBLIC.KEPT"));
        assertEquals("3", status("KEPT-STREAMING", "C").path("last_committed_offset_token").asString());
    }

    @Test
    public void withoutTheLogAServerStartsWithNoChannel() throws Exception {
        stopServer();
        logged = false;
        startServer();
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.LOST (ID NUMBER)");
        final String first = open("LOST-STREAMING", "C");
        append("LOST-STREAMING", "C", first, "1", "{\"id\":1}");
        assertFalse(Files.exists(work.resolve("data").resolve(StreamingChannels.FILE_NAME)));

        stopServer();
        startServer();
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.LOST (ID NUMBER)");
        assertTrue(status("LOST-STREAMING", "C").isMissingNode());
        final HttpResponse<String> reopened = send("PUT", PIPES + "LOST-STREAMING/channels/C", JSON, "{}");
        assertTrue(json(reopened).path("channel_status").path("last_committed_offset_token").isNull());
    }
}
