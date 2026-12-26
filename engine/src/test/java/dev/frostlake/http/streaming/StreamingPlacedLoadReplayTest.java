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
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A batch's load is the one statement of its request the write-ahead log keeps: the role the request took and the
 * schema its session was placed in are no statements of their own, and go with the load's record. A restart runs
 * each load again as the role it ran as and where it read its names: a pipe of its own whose target and function
 * are named without their schema, a batch a role-scoped token sent, a batch of thousands of rows in one statement.
 * Under either way of locking writes.
 */
public class StreamingPlacedLoadReplayTest extends StreamingEndpointTestBase {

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

    /** A token in a JWT's three parts whose scope claim asks for a role; nobody signed it. */
    private static String jwtFor(final String role) {
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"typ\":\"JWT\",\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(("{\"iss\":\"ACCT.USER.SHA256:x\",\"sub\":\"ACCT.USER\",\"scp\":\"session:role:"
                + role + "\"}").getBytes(StandardCharsets.UTF_8)) + ".c2lnbmF0dXJl";
    }

    @Test
    public void aLoadIsRunAgainWhereItReadItsNamesAndAsTheRoleItRanAs() throws Exception {
        streamRestartAndCompare();
    }

    @Test
    public void aLoadIsRunAgainWhereItReadItsNamesAndAsTheRoleItRanAsWhereWritesRunInParallel() throws Exception {
        stopServer();
        parallelWrites = true;
        startServer();
        streamRestartAndCompare();
    }

    private void streamRestartAndCompare() throws Exception {
        sql("CREATE SCHEMA IF NOT EXISTS SDB.PIPED",
            "USE SCHEMA SDB.PIPED",
            "CREATE OR REPLACE TABLE TARGET (ID NUMBER, NAME VARCHAR, BY_ROLE VARCHAR DEFAULT CURRENT_ROLE())",
            "CREATE OR REPLACE FUNCTION SHOUT(S VARCHAR) RETURNS VARCHAR AS 'UPPER(S) || ''!'''",
            """
            CREATE OR REPLACE PIPE P AS COPY INTO TARGET (ID, NAME)
              FROM (SELECT $1:id::NUMBER, SHOUT($1:name::VARCHAR) FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))""",
            "USE SCHEMA SDB.PUBLIC",
            "CREATE OR REPLACE TABLE SDB.PUBLIC.MANY (ID NUMBER, PAD VARCHAR, BY_ROLE VARCHAR DEFAULT CURRENT_ROLE())",
            "CREATE ROLE IF NOT EXISTS WRITER",
            "GRANT USAGE ON DATABASE SDB TO ROLE WRITER",
            "GRANT USAGE ON SCHEMA SDB.PUBLIC TO ROLE WRITER",
            "GRANT USAGE ON SCHEMA SDB.PIPED TO ROLE WRITER",
            "GRANT INSERT, SELECT ON TABLE SDB.PUBLIC.MANY TO ROLE WRITER",
            "GRANT INSERT, SELECT ON TABLE SDB.PIPED.TARGET TO ROLE WRITER",
            "GRANT USAGE ON FUNCTION SDB.PIPED.SHOUT(VARCHAR) TO ROLE WRITER",
            "GRANT MONITOR ON PIPE SDB.PIPED.P TO ROLE WRITER",
            "GRANT OPERATE ON PIPE SDB.PIPED.P TO ROLE WRITER",
            "GRANT ROLE WRITER TO ROLE SYSADMIN");
        final String writer = "Bearer " + jwtFor("WRITER");
        final String pipes = "/v2/streaming/databases/sdb/schemas/piped/pipes/P/channels/";
        final String data = "/v2/streaming/data/databases/sdb/schemas/piped/pipes/P/channels/";

        // The pipe of its own, as the owner and as the role.
        HttpResponse<String> opened = send("PUT", pipes + "C", JSON, "{}");
        assertEquals(200, opened.statusCode(), opened.body());
        assertEquals(200, send("POST", data + "C/rows?continuationToken="
            + json(opened).path("next_continuation_token").asString() + "&offsetToken=1", NDJSON,
            "{\"id\":1,\"name\":\"a\"}\n{\"id\":2,\"name\":\"b\"}\n").statusCode());
        opened = send("PUT", pipes + "W", JSON, "{}", "Authorization", writer);
        assertEquals(200, opened.statusCode(), opened.body());
        assertEquals(200, send("POST", data + "W/rows?continuationToken="
            + json(opened).path("next_continuation_token").asString() + "&offsetToken=1", NDJSON,
            "{\"id\":3,\"name\":\"c\"}\n", "Authorization", writer).statusCode());

        // Thousands of rows in one statement, as the role.
        opened = send("PUT", PIPES + "MANY-STREAMING/channels/W", JSON, "{}", "Authorization", writer);
        assertEquals(200, opened.statusCode(), opened.body());
        final StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 2500; i++) {
            body.append("{\"id\":").append(i).append(",\"pad\":\"row ").append(i).append("\"}\n");
        }
        assertEquals(200, send("POST", DATA + "MANY-STREAMING/channels/W/rows?continuationToken="
            + json(opened).path("next_continuation_token").asString() + "&offsetToken=2500", NDJSON,
            body.toString(), "Authorization", writer).statusCode());

        final String target = "SELECT ID, NAME, BY_ROLE FROM SDB.PIPED.TARGET ORDER BY ID";
        final String many = "SELECT COUNT(*), SUM(ID), MIN(PAD), MIN(BY_ROLE), MAX(BY_ROLE) FROM SDB.PUBLIC.MANY";
        final List<String> targetBefore = rows(target);
        final List<String> manyBefore = rows(many);
        assertEquals(1, targetBefore.size() - 2, String.valueOf(targetBefore));
        assertTrue(targetBefore.get(0).startsWith("1|A!|"), targetBefore.get(0));
        assertTrue(targetBefore.get(1).startsWith("2|B!|"), targetBefore.get(1));
        assertEquals("3|C!|WRITER", targetBefore.get(2));
        assertEquals(Arrays.asList("2500|3126250|row 1|WRITER|WRITER"), manyBefore);

        stopServer();
        final String log = new String(Files.readAllBytes(WriteAheadLog.fileOf(work.resolve("data").resolve("wal.log"))),
            StandardCharsets.ISO_8859_1);
        assertTrue(log.contains("INSERT INTO TARGET (ID, NAME) SELECT"), "the pipe's load is logged as it names its"
            + " target");
        assertFalse(log.contains("USE SCHEMA \"SDB\".\"PIPED\""), "where a load reads its names goes with its record");
        assertFalse(log.contains("USE ROLE IDENTIFIER"), "so does the role it ran as");
        start();
        assertTrue(server.getEngine().getEngine().getWalReplayFailures().isEmpty(),
            String.valueOf(server.getEngine().getEngine().getWalReplayFailures()));

        assertEquals(targetBefore, rows(target));
        assertEquals(manyBefore, rows(many));
        assertEquals("2500", status("MANY-STREAMING", "W").path("last_committed_offset_token").asString());
        assertEquals(2500L, status("MANY-STREAMING", "W").path("rows_inserted").asLong());
    }
}
