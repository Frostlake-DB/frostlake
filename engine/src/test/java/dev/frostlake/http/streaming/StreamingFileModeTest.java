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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The calls a streaming SDK makes beyond the documented API, as its version 1.9.0 makes them: it asks the pipe for a
 * place and a key, writes a large batch there as a zstd-compressed file encrypted with AES-256 in counter mode, the
 * way an S3 client writes an object, and names the file to the channel in place of the rows.
 */
public class StreamingFileModeTest extends StreamingEndpointTestBase {

    private static final byte[] COUNTER = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};

    @BeforeEach
    public void createTable() {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.F (ID NUMBER NOT NULL, NAME VARCHAR)");
    }

    private JsonNode pipeInfo(final String pipe) throws Exception {
        final HttpResponse<String> info = send("POST", PIPES + pipe + ":pipe-info", JSON,
            "{\"generate_new_token\":true,\"encryption_version\":\"AES-CTR-128.1\"}");
        assertEquals(200, info.statusCode(), info.body());
        return json(info);
    }

    /** Rows as the SDK writes them to a file: compressed, then encrypted under the pipe's key. */
    private static byte[] encrypted(final JsonNode info, final String rows) throws Exception {
        final byte[] plain = rows.getBytes(StandardCharsets.UTF_8);
        final ZstdCompressor zstd = new ZstdCompressor();
        final byte[] frame = new byte[zstd.maxCompressedLength(plain.length)];
        final int length = zstd.compress(plain, 0, plain.length, frame, 0, frame.length);
        final Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Base64.getDecoder().decode(
            info.path("encryption_info").path("pipe_key").asString()), "AES"), new IvParameterSpec(COUNTER));
        return cipher.doFinal(frame, 0, length);
    }

    /** A body in the chunks an S3 client sends one in, with the checksum trailer after the last. */
    private static byte[] awsChunked(final byte[] content) throws Exception {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write((Integer.toHexString(content.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        body.write(content);
        body.write("\r\n0\r\nx-amz-checksum-crc32:AAAAAA==\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        return body.toByteArray();
    }

    private static ObjectNode fragment(final JsonNode info, final String path, final int length,
                                       final String endOffsetToken) {
        final ObjectNode fragment = JsonNodeFactory.instance.objectNode();
        fragment.put("file_path", path);
        fragment.put("content_type", "application/x-ndjson");
        fragment.put("file_length_bytes", length);
        fragment.put("fragment_length_bytes", length);
        fragment.put("fragment_start_offset_token", "1");
        fragment.put("fragment_end_offset_token", endOffsetToken);
        fragment.put("fragment_start_byte_offset", 0);
        fragment.put("diversifier", info.path("encryption_info").path("diversifier").asString());
        fragment.put("master_key_id", info.path("encryption_info").path("pipe_key_id").asString());
        fragment.put("iv_base64", Base64.getEncoder().encodeToString(COUNTER));
        fragment.put("encryption_version", "AES-CTR-128.1");
        return fragment;
    }

    @Test
    public void aPipeTellsWhereFilesGoAndTheKeyToEncryptThemWith() throws Exception {
        final JsonNode info = pipeInfo("F-STREAMING");
        for (final String place : new String[] {"rowset_stage_location", "durable_stage_location"}) {
            final JsonNode location = info.path(place);
            assertEquals("S3", location.path("location_type").asString());
            assertEquals("localhost:" + server.getPort(), location.path("storage_endpoint").asString());
            assertTrue(location.path("location").asString().startsWith("frostlake-streaming-files/"),
                location.toString());
            assertTrue(location.path("location").asString().endsWith("/"), location.toString());
            assertEquals("us-east-1", location.path("region").asString());
            assertTrue(location.path("expiry_time_ms").asLong() > System.currentTimeMillis());
            assertTrue(location.path("creds").has("AWS_KEY_ID"), location.toString());
        }
        assertEquals(32, Base64.getDecoder().decode(info.path("encryption_info").path("pipe_key").asString()).length);
        assertEquals("BASE64", info.path("parameter_overrides").path("binary_input_format").asString());

        sql("CREATE OR REPLACE PIPE SDB.PUBLIC.FP AS COPY INTO SDB.PUBLIC.F (ID)"
            + " FROM (SELECT $1:n::NUMBER FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        assertEquals("HEX", pipeInfo("FP").path("parameter_overrides").path("binary_input_format").asString());
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.MISSING' does not exist or not authorized.",
            send("POST", PIPES + "MISSING-STREAMING:pipe-info", JSON, "{}"));
    }

    @Test
    public void aBatchWrittenAsAFileIsLoadedWhenTheChannelIsToldOfIt() throws Exception {
        final JsonNode info = pipeInfo("F-STREAMING");
        final String path = info.path("rowset_stage_location").path("location").asString() + "0.ndjson";
        final byte[] file = encrypted(info,
            "{\"ID\":1,\"NAME\":\"a\"}\n{\"NAME\":\"no id\"}\n{\"ID\":3,\"NAME\":\"c\"}\n");
        final HttpResponse<String> written = sendBytes("PUT", "/" + path + "?x-id=PutObject",
            "application/octet-stream", awsChunked(file), "Content-Encoding", "aws-chunked",
            "x-amz-content-sha256", "STREAMING-UNSIGNED-PAYLOAD-TRAILER",
            "x-amz-decoded-content-length", String.valueOf(file.length), "x-amz-trailer", "x-amz-checksum-crc32");
        assertEquals(200, written.statusCode(), written.body());
        assertTrue(written.headers().firstValue("ETag").orElse("").matches("\"[0-9a-f]{32}\""),
            written.headers().toString());

        final String token = open("F-STREAMING", "C");
        final ArrayNode fragments = JsonNodeFactory.instance.arrayNode();
        fragments.add(fragment(info, path, file.length, "3"));
        final String buffer = DATA + "F-STREAMING/channels/C/filebuffer?continuationToken=" + token
            + "&requestId=11111111-2222-3333-4444-555555555555";
        final HttpResponse<String> told = send("POST", buffer + "&retryCount=0", JSON, fragments.toString());
        assertEquals(200, told.statusCode(), told.body());
        assertEquals(Arrays.asList("1|a", "3|c"), rows("SELECT ID, NAME FROM SDB.PUBLIC.F ORDER BY ID"));
        final JsonNode status = status("F-STREAMING", "C");
        assertEquals("3", status.path("last_committed_offset_token").asString());
        assertEquals(3L, status.path("rows_parsed").asLong());
        assertEquals(2L, status.path("rows_inserted").asLong());
        assertEquals(1L, status.path("rows_error_count").asLong());

        // Told again under its request id, the batch is answered again and not loaded again; the file is gone.
        final HttpResponse<String> again = send("POST", buffer + "&retryCount=1", JSON, fragments.toString());
        assertEquals(200, again.statusCode(), again.body());
        assertEquals(told.body(), again.body());
        assertEquals(Arrays.asList("2"), rows("SELECT COUNT(*) FROM SDB.PUBLIC.F"));
        assertRefused(400, "ERR_INVALID_REQUEST", "The file '" + path + "' was not written to this server.",
            send("POST", DATA + "F-STREAMING/channels/C/filebuffer?continuationToken="
                + json(told).path("next_continuation_token").asString(), JSON, fragments.toString()));
    }

    @Test
    public void aFileIsTakenOnlyUnderAPlaceThisServerHandedOutAndReadOnlyUnderItsKey() throws Exception {
        final JsonNode info = pipeInfo("F-STREAMING");
        assertRefused(403, "AccessDenied", "Access Denied", sendBytes("PUT",
            "/frostlake-streaming-files/not-handed-out/0.ndjson", "application/octet-stream", new byte[] {1, 2, 3}));
        assertRefused(405, "ERR_METHOD_NOT_ALLOWED", "The endpoint is served with PUT, not GET.",
            send("GET", "/frostlake-streaming-files/anything", null, null));

        final String path = info.path("rowset_stage_location").path("location").asString() + "1.ndjson";
        final byte[] file = encrypted(info, "{\"ID\":1}\n");
        assertEquals(200, sendBytes("PUT", "/" + path, "application/octet-stream", file).statusCode());
        final String token = open("F-STREAMING", "C");
        final String buffer = DATA + "F-STREAMING/channels/C/filebuffer?continuationToken=" + token;
        final ObjectNode otherKey = fragment(info, path, file.length, "1");
        otherKey.put("master_key_id", "another");
        assertRefused(400, "ERR_INVALID_REQUEST",
            "The file '" + path + "' is encrypted under a key this server did not hand out.",
            send("POST", buffer, JSON, "[" + otherKey + "]"));
        final ObjectNode beyond = fragment(info, path, file.length, "1");
        beyond.put("fragment_length_bytes", file.length + 1);
        assertRefused(400, "ERR_INVALID_REQUEST", "The file '" + path + "' holds no bytes 0 to " + (file.length + 1)
            + ".", send("POST", buffer, JSON, "[" + beyond + "]"));
        assertRefused(400, "ERR_INVALID_REQUEST", "The request body must be a non-empty array of file fragments.",
            send("POST", buffer, JSON, "[]"));
        // None of the refusals moved the channel on or loaded a row.
        final HttpResponse<String> told = send("POST", buffer, JSON, "[" + fragment(info, path, file.length, "1")
            + "]");
        assertEquals(200, told.statusCode(), told.body());
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.F"));
    }

    @Test
    public void theSdksOwnMetricsAreTakenAndDropped() throws Exception {
        final HttpResponse<String> taken = send("POST", "/telemetry/send/sessionless", JSON, "{\"logs\":[]}");
        assertEquals(200, taken.statusCode(), taken.body());
        assertEquals("{\"code\":null,\"data\":\"Log Received\",\"message\":null,\"success\":true}", taken.body());
    }
}
