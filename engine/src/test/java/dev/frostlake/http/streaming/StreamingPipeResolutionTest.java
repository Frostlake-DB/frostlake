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

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which pipe a request's name stands for: a table's default pipe {@code <TABLE>-STREAMING}, which loads a row's
 * keys by name, or a pipe created over a streaming source, which applies its projection.
 */
public class StreamingPipeResolutionTest extends StreamingEndpointTestBase {

    @Test
    public void aDefaultPipeIsNamedAfterItsTableAsAnIdentifierIsRead() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.PLAIN (ID NUMBER)",
            "CREATE OR REPLACE TABLE SDB.PUBLIC.\"mixedCase\" (\"id\" NUMBER, \"Val\" VARCHAR, VAL VARCHAR)");
        append("plain-streaming", "C", open("plain-streaming", "C"), null, "{\"id\":1}");
        append("PLAIN-STREAMING", "C", open("Plain-Streaming", "C"), null, "{\"id\":2}");
        assertEquals(Arrays.asList("1", "2"), rows("SELECT ID FROM SDB.PUBLIC.PLAIN ORDER BY ID"));

        // A table spelled in quotes is named in quotes: around the whole pipe name, or around the table's part.
        final String whole = "%22mixedCase-STREAMING%22";
        final String part = "%22mixedCase%22-STREAMING";
        final HttpResponse<String> opened = send("PUT", PIPES + whole + "/channels/C", JSON, "{}");
        assertEquals(200, opened.statusCode(), opened.body());
        assertEquals("mixedCase-STREAMING", json(opened).path("channel_status").path("pipe_name").asString());
        // A key is the column spelled the same, else the first column of the same name in another case.
        append(part, "C", json(opened).path("next_continuation_token").asString(), null,
            "{\"id\":1,\"Val\":\"exact\",\"VAL\":\"upper\"}", "{\"ID\":2,\"val\":\"folded\"}");
        assertEquals(Arrays.asList("1|exact|upper", "2|folded|NULL"),
            rows("SELECT \"id\", \"Val\", VAL FROM SDB.PUBLIC.\"mixedCase\" ORDER BY 1"));
        assertEquals(2L, status(part, "C").path("rows_inserted").asLong());

        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.MIXEDCASE' does not exist or not authorized.",
            send("PUT", PIPES + "mixedCase-STREAMING/channels/C", JSON, "{}"));
    }

    @Test
    public void aPipeOrATableThatIsNotThereIsRefused() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.HERE (ID NUMBER)", "CREATE SCHEMA IF NOT EXISTS SDB.OTHER",
            "CREATE OR REPLACE TABLE SDB.OTHER.THERE (ID NUMBER)");
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.MISSING' does not exist or not authorized.",
            send("PUT", PIPES + "MISSING-STREAMING/channels/C", JSON, "{}"));
        assertRefused(404, "ERR_PIPE_DOES_NOT_EXIST_OR_NOT_AUTHORIZED",
            "Pipe 'SDB.PUBLIC.NO_PIPE' does not exist or not authorized.",
            send("PUT", PIPES + "NO_PIPE/channels/C", JSON, "{}"));
        // A table of another schema is not this schema's.
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.THERE' does not exist or not authorized.",
            send("PUT", PIPES + "THERE-STREAMING/channels/C", JSON, "{}"));
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.NOPE.HERE' does not exist or not authorized.",
            send("PUT", "/v2/streaming/databases/sdb/schemas/nope/pipes/HERE-STREAMING/channels/C", JSON, "{}"));
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'NODB.PUBLIC.HERE' does not exist or not authorized.",
            send("PUT", "/v2/streaming/databases/nodb/schemas/public/pipes/HERE-STREAMING/channels/C", JSON, "{}"));
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.MISSING' does not exist or not authorized.",
            send("POST", "/v2/streaming/data/databases/sdb/schemas/public/tables/missing/rows", NDJSON,
                "{\"id\":1}\n"));

        final HttpResponse<String> other = send("PUT",
            "/v2/streaming/databases/sdb/schemas/other/pipes/THERE-STREAMING/channels/C", JSON, "{}");
        assertEquals(200, other.statusCode(), other.body());
        assertEquals("OTHER", json(other).path("channel_status").path("schema_name").asString());
    }

    @Test
    public void aTableDroppedUnderAChannelInvalidatesItUntilItIsOpenedAgain() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.GONE (ID NUMBER)");
        final String token = open("GONE-STREAMING", "C");
        sql("DROP TABLE SDB.PUBLIC.GONE");
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.GONE' does not exist or not authorized.",
            send("POST", DATA + "GONE-STREAMING/channels/C/rows?continuationToken=" + token, NDJSON, "{\"id\":1}\n"));
        assertEquals("ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            status("GONE-STREAMING", "C").path("channel_status_code").asString());
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.GONE (ID NUMBER)");
        append("GONE-STREAMING", "C", open("GONE-STREAMING", "C"), null, "{\"id\":2}");
        assertEquals("SUCCESS", status("GONE-STREAMING", "C").path("channel_status_code").asString());
        assertEquals(Arrays.asList("2"), rows("SELECT ID FROM SDB.PUBLIC.GONE"));
    }

    @Test
    public void aStreamingPipeAppliesItsProjectionToEachRow() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.TARGET (COL1 VARCHAR, COL2 NUMBER, SEEN TIMESTAMP_NTZ, RAW VARIANT,"
                + " NOTE VARCHAR DEFAULT 'dflt')",
            "USE SCHEMA SDB.PUBLIC",
            """
            CREATE OR REPLACE PIPE SDB.PUBLIC.MY_PIPE AS COPY INTO TARGET (COL1, COL2, SEEN, RAW)
              FROM (SELECT UPPER($1:field1::STRING) AS COL1, $1:field2::NUMBER * 2, $1:ts::TIMESTAMP_NTZ, $1
                      FROM TABLE (DATA_SOURCE(TYPE => 'STREAMING')))""",
            "CREATE SCHEMA IF NOT EXISTS SDB.ELSEWHERE", "USE SCHEMA SDB.ELSEWHERE");
        final String token = open("my_pipe", "C");
        final String next = append("MY_PIPE", "C", token, "3",
            "{\"field1\":\"a\",\"field2\":21,\"ts\":\"2026-01-02T03:04:05Z\"}",
            "{\"field1\":\"b\",\"field2\":\"not a number\"}",
            "{\"FIELD1\":\"other case\",\"field2\":1}");
        assertEquals(Arrays.asList(
            "A|42|2026-01-02 03:04:05.000|{\"field1\":\"a\",\"field2\":21,\"ts\":\"2026-01-02T03:04:05Z\"}|dflt",
            "NULL|2|NULL|{\"FIELD1\":\"other case\",\"field2\":1}|dflt"),
            rows("SELECT COL1, COL2, SEEN::VARCHAR, TO_JSON(RAW), NOTE FROM SDB.PUBLIC.TARGET ORDER BY COL2 DESC"));
        final JsonNode status = status("MY_PIPE", "C");
        assertEquals("MY_PIPE", status.path("pipe_name").asString());
        assertEquals(2L, status.path("rows_inserted").asLong());
        assertEquals(1L, status.path("rows_error_count").asLong());
        assertEquals("3", status.path("last_committed_offset_token").asString());

        // The pipe is read anew for each batch: replaced, it loads by its new projection.
        sql("""
            CREATE OR REPLACE PIPE SDB.PUBLIC.MY_PIPE AS COPY INTO SDB.PUBLIC.TARGET (COL1)
              FROM (SELECT src.$1:field1::STRING || '!' FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')) src)""");
        append("MY_PIPE", "C", next, "4", "{\"field1\":\"c\"}");
        assertEquals(Arrays.asList("c!|NULL"), rows("SELECT COL1, COL2 FROM SDB.PUBLIC.TARGET WHERE COL1 = 'c!'"));
    }

    @Test
    public void aPipeOverAStageTakesNoRows() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.STAGED (C VARCHAR)", "CREATE OR REPLACE STAGE SDB.PUBLIC.ST",
            "CREATE OR REPLACE PIPE SDB.PUBLIC.FILE_PIPE AS COPY INTO SDB.PUBLIC.STAGED FROM @SDB.PUBLIC.ST");
        assertRefused(400, "ERR_PIPE_NOT_STREAMING",
            "Pipe 'SDB.PUBLIC.FILE_PIPE' does not load from TABLE(DATA_SOURCE(TYPE => 'STREAMING')).",
            send("PUT", PIPES + "FILE_PIPE/channels/C", JSON, "{}"));
    }

    @Test
    public void aViewIsNoTargetOfADefaultPipe() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.BASE (ID NUMBER)",
            "CREATE OR REPLACE VIEW SDB.PUBLIC.VW AS SELECT ID FROM SDB.PUBLIC.BASE");
        assertRefused(400, "ERR_PIPE_STATEMENT_FAILED",
            "SQL compilation error:\nINSERT statement's target must be a table",
            send("PUT", PIPES + "VW-STREAMING/channels/C", JSON, "{}"));
        assertTrue(status("VW-STREAMING", "C").isMissingNode());
    }
}
