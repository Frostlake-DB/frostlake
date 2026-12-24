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

import io.airlift.compress.zstd.ZstdCompressor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A channel's life over the Snowpipe Streaming REST API: the ingest host and the scoped token, the open, batches of
 * rows under continuation tokens and offset tokens, the status, the drop.
 */
public class StreamingChannelLifeCycleTest extends StreamingEndpointTestBase {

    @BeforeEach
    public void createTable() {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.T (ID NUMBER, C1 NUMBER, TS STRING)");
    }

    @Test
    public void theIngestHostIsTheHostTheClientReachedWithoutItsPort() throws Exception {
        final HttpResponse<String> host = send("GET", "/v2/streaming/hostname", null, null);
        assertEquals(200, host.statusCode());
        assertEquals("localhost", host.body());
        assertTrue(host.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"));
        assertRefused(405, "ERR_METHOD_NOT_ALLOWED", "The endpoint is served with GET, not POST.",
            send("POST", "/v2/streaming/hostname", JSON, "{}"));
    }

    @Test
    public void aScopedTokenIsAnsweredAsTextAndOpensTheChannelEndpoints() throws Exception {
        final HttpResponse<String> exchanged = send("POST", "/oauth/token", "application/x-www-form-urlencoded",
            "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&scope=localhost",
            "Authorization", "Bearer any.jwt.here");
        assertEquals(200, exchanged.statusCode(), exchanged.body());
        final String[] parts = exchanged.body().split("\\.");
        assertEquals(3, parts.length, exchanged.body());
        final JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
        assertEquals("HS256", header.path("alg").asString());
        final JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertEquals("localhost", claims.path("aud").asString());
        assertEquals(3600L, claims.path("exp").asLong() - claims.path("iat").asLong());

        final HttpResponse<String> opened = send("PUT", PIPES + "T-STREAMING/channels/CH", JSON, "{}",
            "Authorization", "Bearer " + exchanged.body());
        assertEquals(200, opened.statusCode(), opened.body());
    }

    @Test
    public void aChannelIsOpenedWrittenReadAndDropped() throws Exception {
        final HttpResponse<String> opened = send("PUT", PIPES + "T-STREAMING/channels/MY_CHANNEL", JSON, "{}");
        assertEquals(200, opened.statusCode(), opened.body());
        final JsonNode first = json(opened).path("channel_status");
        assertEquals("SDB", first.path("database_name").asString());
        assertEquals("PUBLIC", first.path("schema_name").asString());
        assertEquals("T-STREAMING", first.path("pipe_name").asString());
        assertEquals("MY_CHANNEL", first.path("channel_name").asString());
        assertEquals("SUCCESS", first.path("channel_status_code").asString());
        assertTrue(first.path("last_committed_offset_token").isNull());
        assertTrue(first.path("created_on_ms").asLong() > 0L);
        assertEquals(0L, first.path("rows_inserted").asLong());
        assertEquals(0L, first.path("rows_parsed").asLong());
        assertEquals(0L, first.path("rows_error_count").asLong());
        assertTrue(first.path("last_error_message").isNull());
        assertTrue(first.path("last_error_offset_upper_bound").isNull());
        assertTrue(first.path("last_error_timestamp").isNull());
        assertTrue(first.has("snowflake_avg_processing_latency_ms"));

        final String token = json(opened).path("next_continuation_token").asString();
        final String second = append("T-STREAMING", "MY_CHANNEL", token, "1",
            "{\"id\":1,\"c1\":10,\"ts\":\"2026-01-02T03:04:05Z\"}", "{\"id\":2,\"c1\":20,\"ts\":\"later\"}");
        assertNotEquals(token, second);
        append("T-STREAMING", "MY_CHANNEL", second, "2", "{\"id\":3,\"c1\":30}\r");
        assertEquals(Arrays.asList("1|10|2026-01-02T03:04:05Z", "2|20|later", "3|30|NULL"),
            rows("SELECT ID, C1, TS FROM SDB.PUBLIC.T ORDER BY ID"));

        final JsonNode status = status("T-STREAMING", "MY_CHANNEL");
        assertEquals("2", status.path("last_committed_offset_token").asString());
        assertEquals(3L, status.path("rows_inserted").asLong());
        assertEquals(3L, status.path("rows_parsed").asLong());
        assertEquals(0L, status.path("rows_error_count").asLong());
        assertEquals("SUCCESS", status.path("channel_status_code").asString());

        final HttpResponse<String> dropped = send("DELETE", PIPES + "T-STREAMING/channels/MY_CHANNEL", JSON, "{}");
        assertEquals(200, dropped.statusCode(), dropped.body());
        assertEquals("2", json(dropped).path("last_committed_offset_token").asString());
        assertTrue(status("T-STREAMING", "MY_CHANNEL").isMissingNode());
        assertRefused(404, "ERR_CHANNEL_DOES_NOT_EXIST_OR_IS_NOT_AUTHORIZED",
            "Channel 'MY_CHANNEL' of pipe 'SDB.PUBLIC.T-STREAMING' does not exist or not authorized.",
            send("DELETE", PIPES + "T-STREAMING/channels/MY_CHANNEL", null, null));
        assertRefused(404, "ERR_CHANNEL_DOES_NOT_EXIST_OR_IS_NOT_AUTHORIZED",
            "Channel 'MY_CHANNEL' of pipe 'SDB.PUBLIC.T-STREAMING' does not exist or not authorized.",
            send("POST", DATA + "T-STREAMING/channels/MY_CHANNEL/rows?continuationToken=" + second, NDJSON,
                "{\"id\":4}\n"));
        assertEquals(Arrays.asList("3"), rows("SELECT COUNT(*) FROM SDB.PUBLIC.T"));
    }

    @Test
    public void namesInTheAddressAreReadInAnyCase() throws Exception {
        final String token = open("t-streaming", "ch");
        append("T-Streaming", "Ch", token, null, "{\"ID\":1}");
        assertEquals("CH", status("t-STREAMING", "cH").path("channel_name").asString());
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.T"));
    }

    @Test
    public void openingAChannelAgainKeepsItsOffsetTokenAndEndsItsOldContinuationToken() throws Exception {
        final String first = open("T-STREAMING", "CH");
        final String second = append("T-STREAMING", "CH", first, "20", "{\"id\":1}");

        final HttpResponse<String> reopened = send("PUT", PIPES + "T-STREAMING/channels/CH", JSON,
            "{\"fail_on_uncommitted_rows\":true}");
        assertEquals(200, reopened.statusCode(), reopened.body());
        assertEquals("20", json(reopened).path("channel_status").path("last_committed_offset_token").asString());
        assertEquals(1L, json(reopened).path("channel_status").path("rows_inserted").asLong());
        final String fresh = json(reopened).path("next_continuation_token").asString();

        assertRefused(409, "STALE_CONTINUATION_TOKEN_SEQUENCER",
            "Channel sequencer in the continuation token is stale. Please reopen the channel",
            send("POST", DATA + "T-STREAMING/channels/CH/rows?continuationToken=" + second, NDJSON,
                "{\"id\":2}\n"));
        append("T-STREAMING", "CH", fresh, "21", "{\"id\":3}");
        assertEquals(Arrays.asList("1", "3"), rows("SELECT ID FROM SDB.PUBLIC.T ORDER BY ID"));
        assertEquals("21", status("T-STREAMING", "CH").path("last_committed_offset_token").asString());
    }

    @Test
    public void anOpenMaySetTheOffsetToken() throws Exception {
        final HttpResponse<String> opened = send("PUT", PIPES + "T-STREAMING/channels/CH", JSON,
            "{\"offset_token\":\"0\"}");
        assertEquals(200, opened.statusCode(), opened.body());
        assertEquals("0", json(opened).path("channel_status").path("last_committed_offset_token").asString());
        assertEquals("0", status("T-STREAMING", "CH").path("last_committed_offset_token").asString());
    }

    @Test
    public void aContinuationTokenIsGoodForOneBatch() throws Exception {
        final String first = open("T-STREAMING", "CH");
        final String rows = DATA + "T-STREAMING/channels/CH/rows";
        assertRefused(400, "ERR_INVALID_REQUEST", "The continuationToken query parameter is required.",
            send("POST", rows, NDJSON, "{\"id\":1}\n"));
        assertRefused(400, "ERR_INVALID_REQUEST", "The continuation token is not one this service issued.",
            send("POST", rows + "?continuationToken=abc", NDJSON, "{\"id\":1}\n"));
        append("T-STREAMING", "CH", first, null, "{\"id\":1}");
        assertRefused(409, "ERR_CHANNEL_HAS_INVALID_ROW_SEQUENCER",
            "Row sequencer in the continuation token is not the channel's next. Please reopen the channel",
            send("POST", rows + "?continuationToken=" + first, NDJSON, "{\"id\":2}\n"));
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.T"));
    }

    @Test
    public void aBatchSentAgainUnderItsRequestIdIsAnsweredAgainAndLoadedOnce() throws Exception {
        final String first = open("T-STREAMING", "CH");
        final String rows = DATA + "T-STREAMING/channels/CH/rows?continuationToken=" + first
            + "&endOffsetToken=5&requestId=5d80f170-343d-40e4-9ba2-b0a45c6774ad";
        final HttpResponse<String> sent = send("POST", rows + "&retryCount=0", NDJSON, "{\"id\":1}\n");
        assertEquals(200, sent.statusCode(), sent.body());
        final HttpResponse<String> again = send("POST", rows + "&retryCount=1", NDJSON, "{\"id\":1}\n");
        assertEquals(200, again.statusCode(), again.body());
        assertEquals(sent.body(), again.body());
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.T"));
        assertEquals(1L, status("T-STREAMING", "CH").path("rows_parsed").asLong());
        assertEquals("5", status("T-STREAMING", "CH").path("last_committed_offset_token").asString());
    }

    @Test
    public void theEndOffsetTokenOfABatchIsTheOneCommitted() throws Exception {
        final String first = open("T-STREAMING", "CH");
        final HttpResponse<String> sent = send("POST", DATA + "T-STREAMING/channels/CH/rows?continuationToken="
            + first + "&startOffsetToken=10&endOffsetToken=12", NDJSON, "{\"id\":10}\n{\"id\":11}\n{\"id\":12}\n");
        assertEquals(200, sent.statusCode(), sent.body());
        assertEquals("12", status("T-STREAMING", "CH").path("last_committed_offset_token").asString());
    }

    @Test
    public void aBatchIsReadCompressed() throws Exception {
        final String first = open("T-STREAMING", "CH");
        final ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(packed)) {
            gzip.write("{\"id\":1}\n{\"id\":2}\n".getBytes(StandardCharsets.UTF_8));
        }
        final HttpResponse<String> sent = sendBytes("POST", DATA + "T-STREAMING/channels/CH/rows?continuationToken="
            + first, NDJSON, packed.toByteArray(), "Content-Encoding", "gzip");
        assertEquals(200, sent.statusCode(), sent.body());
        final String second = json(sent).path("next_continuation_token").asString();
        final byte[] plain = "{\"id\":3}\n".getBytes(StandardCharsets.UTF_8);
        final ZstdCompressor zstd = new ZstdCompressor();
        final byte[] frame = new byte[zstd.maxCompressedLength(plain.length)];
        final int length = zstd.compress(plain, 0, plain.length, frame, 0, frame.length);
        final HttpResponse<String> third = sendBytes("POST", DATA + "T-STREAMING/channels/CH/rows?continuationToken="
            + second, NDJSON, Arrays.copyOf(frame, length), "Content-Encoding", "zstd");
        assertEquals(200, third.statusCode(), third.body());
        assertEquals(Arrays.asList("1", "2", "3"), rows("SELECT ID FROM SDB.PUBLIC.T ORDER BY ID"));

        assertRefused(415, "ERR_UNSUPPORTED_CONTENT_ENCODING",
            "The Content-Encoding 'br' is not supported; send gzip, zstd or no encoding.",
            sendBytes("POST", DATA + "T-STREAMING/channels/CH/rows?continuationToken="
                + json(third).path("next_continuation_token").asString(), NDJSON, plain, "Content-Encoding", "br"));
    }

    @Test
    public void anEmptyBatchAndOneOverFourMegabytesAreRefused() throws Exception {
        final String first = open("T-STREAMING", "CH");
        final String rows = DATA + "T-STREAMING/channels/CH/rows?continuationToken=" + first;
        assertRefused(400, "ERR_INVALID_REQUEST", "The request body must be a non-empty NDJSON rowset.",
            send("POST", rows, NDJSON, "\n\n"));
        final byte[] large = new byte[StreamingIngestHandler.MAX_APPEND_BYTES + 1];
        Arrays.fill(large, (byte) ' ');
        assertRefused(413, "ERR_PAYLOAD_TOO_LARGE", "The request payload is larger than the 4 MB an append takes.",
            sendBytes("POST", rows, NDJSON, large));
        // Neither moved the channel on: the token is still its next.
        append("T-STREAMING", "CH", first, null, "{\"id\":1}");
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.T"));
    }

    @Test
    public void theStatusOfSeveralChannelsLeavesOutTheOnesNobodyOpened() throws Exception {
        open("T-STREAMING", "A");
        open("T-STREAMING", "B");
        final HttpResponse<String> status = send("POST", PIPES + "T-STREAMING:bulk-channel-status", JSON,
            "{\"channel_names\":[\"A\",\"b\",\"NOPE\"]}");
        assertEquals(200, status.statusCode(), status.body());
        final JsonNode statuses = json(status).path("channel_statuses");
        assertEquals(2, statuses.size(), status.body());
        assertEquals("A", statuses.path("A").path("channel_name").asString());
        assertEquals("B", statuses.path("b").path("channel_name").asString());
        assertFalse(statuses.has("NOPE"));
        assertRefused(400, "ERR_INVALID_REQUEST", "The body must hold channel_names, an array of channel names.",
            send("POST", PIPES + "T-STREAMING:bulk-channel-status", JSON, "{}"));
    }

    @Test
    public void theElasticChannelTakesRowsWithoutBeingOpened() throws Exception {
        final HttpResponse<String> byTable = send("POST",
            "/v2/streaming/data/databases/sdb/schemas/public/tables/t/rows?requestId=r1&retryCount=0", NDJSON,
            "{\"id\":1}\n{\"id\":\"x\"}\n");
        assertEquals(200, byTable.statusCode(), byTable.body());
        assertEquals("{\"message\":\"OK\"}", byTable.body());
        final HttpResponse<String> byPipe = send("POST", DATA + "T-STREAMING/channels/ELASTIC/rows", NDJSON,
            "{\"id\":2}\n");
        assertEquals(200, byPipe.statusCode(), byPipe.body());
        assertEquals(Arrays.asList("1", "2"), rows("SELECT ID FROM SDB.PUBLIC.T ORDER BY ID"));

        final JsonNode status = status("T-STREAMING", "ELASTIC");
        assertEquals("ELASTIC", status.path("channel_name").asString());
        assertEquals("T-STREAMING", status.path("pipe_name").asString());
        assertEquals(2L, status.path("rows_inserted").asLong());
        assertEquals(3L, status.path("rows_parsed").asLong());
        assertEquals(1L, status.path("rows_error_count").asLong());
        assertTrue(status.path("last_committed_offset_token").isNull());
        assertTrue(status.path("last_error_offset_upper_bound").isNull());

        assertRefused(400, "ERR_INVALID_REQUEST", "A request to the ELASTIC channel carries no continuationToken,"
            + " offsetToken, startOffsetToken or endOffsetToken.",
            send("POST", DATA + "T-STREAMING/channels/ELASTIC/rows?offsetToken=1", NDJSON, "{\"id\":3}\n"));
        assertRefused(400, "ERR_INVALID_REQUEST",
            "ELASTIC names the channel every pipe has without its being opened.",
            send("PUT", PIPES + "T-STREAMING/channels/ELASTIC", JSON, "{}"));
        assertRefused(400, "ERR_INVALID_REQUEST", "The ELASTIC channel is its pipe's and cannot be dropped.",
            send("DELETE", PIPES + "T-STREAMING/channels/ELASTIC", null, null));
    }

    @Test
    public void anAddressNoEndpointServesIsAnsweredWithItsCode() throws Exception {
        assertRefused(404, "ERR_ENDPOINT_NOT_FOUND",
            "No Snowpipe Streaming endpoint at GET /v2/streaming/databases/sdb.",
            send("GET", "/v2/streaming/databases/sdb", null, null));
        assertRefused(400, "ERR_INVALID_REQUEST", "The request body is not valid JSON.",
            send("PUT", PIPES + "T-STREAMING/channels/CH", JSON, "{"));
    }
}
