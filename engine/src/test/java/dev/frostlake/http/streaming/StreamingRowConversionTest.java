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

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a default pipe loads a row: each key into the column of its name, converted to the column's type, a missing
 * key as NULL or the column's default, and a row that cannot be loaded counted on the channel while the others load.
 */
public class StreamingRowConversionTest extends StreamingEndpointTestBase {

    @Test
    public void aValueIsConvertedToItsColumnsType() throws Exception {
        sql("""
            CREATE OR REPLACE TABLE SDB.PUBLIC.K (ID NUMBER(10,0), NAME VARCHAR(10), AMOUNT NUMBER(10,2), F FLOAT,
                B BOOLEAN, D DATE, TM TIME, NTZ TIMESTAMP_NTZ, LTZ TIMESTAMP_LTZ, TZ TIMESTAMP_TZ, O OBJECT,
                V VARIANT, A ARRAY, BIN BINARY)""");
        final String token = open("K-STREAMING", "C");
        append("K-STREAMING", "C", token, null,
            "{\"id\":1,\"name\":\"text\",\"amount\":12.345,\"f\":1.5,\"b\":true,\"d\":\"2026-01-02\","
                + "\"tm\":\"20:57:01\",\"ntz\":\"2013-04-28T20:57:01.123456789\","
                + "\"ltz\":\"2013-04-28T20:57:01+07:00\",\"tz\":\"2013-04-28T20:57:01-07:00\","
                + "\"o\":{\"k\":[1,{\"x\":null}]},\"v\":{\"a\":1},\"a\":[1,\"two\",null],\"bin\":\"aGVsbG8=\"}",
            "{\"id\":\"2\",\"name\":7,\"amount\":\"7.5\",\"f\":\"2.5\",\"b\":\"false\","
                + "\"d\":\"2013-04-28T20:57:01.123456+07:00\",\"tm\":\"20:57\",\"ntz\":\"2013-04-28\","
                + "\"ltz\":\"2013-04-28T20:57\",\"tz\":\"2013-04-28T20:57:01\",\"o\":\"{\\\"s\\\":1}\","
                + "\"v\":\"it's a \\\\ string\",\"a\":[]}",
            "{\"id\":3,\"name\":true,\"b\":1,\"v\":[1,2]}",
            "{\"id\":4,\"name\":{\"x\":1},\"b\":0.0,\"v\":12.50}");
        assertEquals(Arrays.asList(
            "1|text|12.35|1.5|true|2026-01-02|20:57:01|2013-04-28 20:57:01.123456789"
                + "|2013-04-28 13:57:01.000 Z|2013-04-28 20:57:01.000 -0700",
            "2|7|7.50|2.5|false|2013-04-28|20:57:00|2013-04-28 00:00:00.000000000"
                + "|2013-04-28 20:57:00.000 Z|2013-04-28 20:57:01.000 Z",
            "3|true|NULL|NULL|true|NULL|NULL|NULL|NULL|NULL",
            "4|{\"x\":1}|NULL|NULL|false|NULL|NULL|NULL|NULL|NULL"),
            rows("""
                SELECT ID, NAME, AMOUNT::VARCHAR, F::VARCHAR, B, D::VARCHAR, TM::VARCHAR,
                       TO_VARCHAR(NTZ, 'YYYY-MM-DD HH24:MI:SS.FF9'),
                       TO_VARCHAR(LTZ, 'YYYY-MM-DD HH24:MI:SS.FF3 TZHTZM'),
                       TO_VARCHAR(TZ, 'YYYY-MM-DD HH24:MI:SS.FF3 TZHTZM')
                  FROM SDB.PUBLIC.K ORDER BY ID"""));
        assertEquals(Arrays.asList(
            "1|{\"k\":[1,{\"x\":null}]}|{\"a\":1}|OBJECT|[1,\"two\",null]|68656C6C6F",
            "2|{\"s\":1}|\"it's a \\\\ string\"|VARCHAR|[]|NULL",
            "3|NULL|[1,2]|ARRAY|NULL|NULL",
            "4|NULL|12.5|DECIMAL|NULL|NULL"),
            rows("""
                SELECT ID, TO_JSON(O), TO_JSON(V), TYPEOF(V), TO_JSON(A), HEX_ENCODE(BIN)
                  FROM SDB.PUBLIC.K ORDER BY ID"""));
        final JsonNode status = status("K-STREAMING", "C");
        assertEquals(4L, status.path("rows_inserted").asLong(), status.toString());
        assertEquals(0L, status.path("rows_error_count").asLong(), status.toString());
    }

    @Test
    public void aMissingKeyIsNullOrTheColumnsOwnValueAndAJsonNullIsNull() throws Exception {
        sql("""
            CREATE OR REPLACE TABLE SDB.PUBLIC.D (ID NUMBER, NAME VARCHAR, V VARIANT, O OBJECT,
                SEQ NUMBER AUTOINCREMENT START 100 INCREMENT 10, NOTE VARCHAR DEFAULT 'dflt')""");
        final String token = open("D-STREAMING", "C");
        append("D-STREAMING", "C", token, null,
            "{\"id\":1}",
            "{\"id\":2,\"name\":null,\"v\":null,\"o\":null,\"note\":null}",
            "{\"id\":3,\"note\":\"own\",\"seq\":7,\"no_such_column\":\"left out\"}",
            "{\"id\":4,\"note\":\"mine\"}");
        assertEquals(Arrays.asList(
            "1|NULL|true|NULL|true|dflt",
            "2|NULL|false|NULL_VALUE|true|NULL",
            "3|NULL|true|NULL|false|own",
            "4|NULL|true|NULL|true|mine"),
            rows("SELECT ID, NAME, V IS NULL, TYPEOF(V), SEQ >= 100, NOTE FROM SDB.PUBLIC.D ORDER BY ID"));
        assertEquals(Arrays.asList("7"), rows("SELECT SEQ FROM SDB.PUBLIC.D WHERE ID = 3"));
        assertEquals(Arrays.asList("3"), rows("SELECT COUNT(DISTINCT SEQ) FROM SDB.PUBLIC.D WHERE ID <> 3"));
        assertEquals(4L, status("D-STREAMING", "C").path("rows_inserted").asLong());
    }

    @Test
    public void aRowThatCannotBeLoadedIsCountedAndTheOthersAreLoaded() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.E (ID NUMBER(10,0) NOT NULL, NAME VARCHAR(5), O OBJECT)");
        final String token = open("E-STREAMING", "C");
        final String next = append("E-STREAMING", "C", token, "7",
            "{\"id\":1,\"name\":\"one\"}",
            "{\"id\":\"abc\"}",
            "{\"name\":\"no id\"}",
            "this is not json",
            "[1,2]",
            "{\"id\":2,\"name\":\"far too long\"}",
            "{\"id\":3,\"o\":[1]}",
            "{\"id\":4,\"name\":\"four\"}");
        assertEquals(Arrays.asList("1|one", "4|four"), rows("SELECT ID, NAME FROM SDB.PUBLIC.E ORDER BY ID"));
        JsonNode status = status("E-STREAMING", "C");
        assertEquals(8L, status.path("rows_parsed").asLong(), status.toString());
        assertEquals(2L, status.path("rows_inserted").asLong(), status.toString());
        assertEquals(6L, status.path("rows_error_count").asLong(), status.toString());
        assertEquals("7", status.path("last_committed_offset_token").asString());
        assertEquals("7", status.path("last_error_offset_upper_bound").asString());
        assertEquals("DML operation to table SDB.PUBLIC.E failed on column O with error: Failed to cast variant"
            + " value [1] to OBJECT", status.path("last_error_message").asString());
        assertTrue(status.path("last_error_timestamp_ms").asLong() > 0L, status.toString());
        assertFalse(status.path("last_error_timestamp").isNull(), status.toString());
        assertEquals("SUCCESS", status.path("channel_status_code").asString());

        // A batch of rejected rows alone commits its offset token all the same, and the channel goes on.
        final String third = append("E-STREAMING", "C", next, "8", "{\"id\":\"abc\"}");
        status = status("E-STREAMING", "C");
        assertEquals("8", status.path("last_committed_offset_token").asString());
        assertEquals(7L, status.path("rows_error_count").asLong(), status.toString());
        assertEquals("DML operation to table SDB.PUBLIC.E failed on column ID with error: Numeric value 'abc' is"
            + " not recognized", status.path("last_error_message").asString());
        append("E-STREAMING", "C", third, "9", "not json either", "{\"id\":5}");
        status = status("E-STREAMING", "C");
        assertEquals("Row 1 is not valid JSON.", status.path("last_error_message").asString());
        append("E-STREAMING", "C", open("E-STREAMING", "C"), "10", "5");
        assertEquals("Row 1 is not a JSON object.", status("E-STREAMING", "C").path("last_error_message").asString());
        assertEquals(Arrays.asList("1", "4", "5"), rows("SELECT ID FROM SDB.PUBLIC.E ORDER BY ID"));
    }

    @Test
    public void theRowsAtFaultAreFoundTogetherAndNotByLoadingHalves() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.F (ID NUMBER(10,0) NOT NULL, NAME VARCHAR(5))");
        final String token = open("F-STREAMING", "C");
        final String[] batch = new String[3000];
        int bad = 0;
        for (int i = 0; i < batch.length; i++) {
            final boolean faulty = i % 111 == 17;
            // By turns a text that is no number, a text too long and a missing key.
            final String row = !faulty ? "{\"id\":" + i + "}" : bad % 3 == 0 ? "{\"id\":\"bad " + i + "\"}"
                : bad % 3 == 1 ? "{\"id\":" + i + ",\"name\":\"too long " + i + "\"}" : "{\"name\":\"n\"}";
            bad += faulty ? 1 : 0;
            batch[i] = row;
        }
        assertEquals(27, bad);
        append("F-STREAMING", "C", token, "3000", batch);
        assertEquals(Arrays.asList("2973|2973"), rows("SELECT COUNT(*), COUNT(DISTINCT ID) FROM SDB.PUBLIC.F"));
        final JsonNode status = status("F-STREAMING", "C");
        assertEquals(3000L, status.path("rows_parsed").asLong(), status.toString());
        assertEquals(2973L, status.path("rows_inserted").asLong(), status.toString());
        assertEquals(27L, status.path("rows_error_count").asLong(), status.toString());
        assertEquals("3000", status.path("last_committed_offset_token").asString());
        assertEquals("DML operation to table SDB.PUBLIC.F failed on column ID with error: NULL result in a non-nullable"
            + " column", status.path("last_error_message").asString());
        // The channel's opening loads no row; then the batch whole, the others without the rows at fault, and the last of these alone for its sentence.
        assertEquals(Arrays.asList("2|2"), rows("SELECT COUNT_IF(EXECUTION_STATUS LIKE 'FAILED%'),"
            + " COUNT_IF(EXECUTION_STATUS = 'SUCCESS') FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY(RESULT_LIMIT => 1000))"
            + " WHERE QUERY_TEXT LIKE 'INSERT INTO \"SDB\".\"PUBLIC\".\"F\"%'"));
    }

    @Test
    public void aLargeBatchWithRowsAtFaultLoadsTheOthersInOneCommit() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.L (ID NUMBER(10,0), PAD VARCHAR)",
            "CREATE OR REPLACE STREAM SDB.PUBLIC.LS ON TABLE SDB.PUBLIC.L");
        final String token = open("L-STREAMING", "C");
        final int rows = 2 * StreamingLoader.STATEMENT_ROWS + 500;
        final String[] batch = new String[rows];
        for (int i = 0; i < rows; i++) {
            final boolean bad = i == 17 || i == StreamingLoader.STATEMENT_ROWS + 1 || i == rows - 1;
            batch[i] = "{\"id\":" + (bad ? "\"bad " + i + "\"" : String.valueOf(i)) + ",\"pad\":\"p" + i + "\"}";
        }
        append("L-STREAMING", "C", token, String.valueOf(rows), batch);
        assertEquals(Arrays.asList((rows - 3) + "|0|" + (rows - 2)),
            rows("SELECT COUNT(*), MIN(ID), MAX(ID) FROM SDB.PUBLIC.L"));
        assertEquals(Arrays.asList(String.valueOf(rows - 3)),
            rows("SELECT COUNT(*) FROM SDB.PUBLIC.LS WHERE METADATA$ACTION = 'INSERT'"));
        final JsonNode status = status("L-STREAMING", "C");
        assertEquals(rows, status.path("rows_parsed").asLong());
        assertEquals(rows - 3, status.path("rows_inserted").asLong());
        assertEquals(3L, status.path("rows_error_count").asLong());
        assertEquals("DML operation to table SDB.PUBLIC.L failed on column ID with error: Numeric value 'bad "
            + (rows - 1) + "' is not recognized", status.path("last_error_message").asString());
    }
}
