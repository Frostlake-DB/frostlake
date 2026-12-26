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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.executor.copy.StreamedBatch;
import dev.frostlake.metastore.QueryHistory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A batch reaches the engine as values, not as text: the statement that loads it is one short INSERT over the
 * streaming source, the same for every batch of a pipe and of rows that name the same defaulted columns, and it
 * holds none of the rows. The source stands for a batch only while the endpoint loads one; to a client it is a
 * table function nobody can call.
 */
public class StreamingBatchAsValuesTest extends StreamingEndpointTestBase {

    /** The texts the query history lists for the loads run so far, oldest first. */
    private List<String> loads() {
        final List<String> texts = new ArrayList<>();
        for (final QueryHistory statement : server.getEngine().getEngine().getExecutor().getQueryHistoryTracker()
                .getAllHistory()) {
            if (statement.getQueryText() != null && statement.getQueryText().startsWith("INSERT INTO")) {
                texts.add(statement.getQueryText());
            }
        }
        return texts;
    }

    /** The longest text the query history holds. */
    private int longestText() {
        int longest = 0;
        for (final QueryHistory statement : server.getEngine().getEngine().getExecutor().getQueryHistoryTracker()
                .getAllHistory()) {
            longest = Math.max(longest, statement.getQueryText() == null ? 0 : statement.getQueryText().length());
        }
        return longest;
    }

    private static String pad(final char filler, final int characters) {
        final char[] text = new char[characters];
        Arrays.fill(text, filler);
        return new String(text);
    }

    /** What a statement sent as a client sends it answers: its refusal, or null where it is run. */
    private String refusalOf(final String statement) {
        final ConcurrentDatabaseEngine engine = server.getEngine();
        try {
            final ExecutionResult result = engine.execute(statement, engine.getOrCreateSession("streaming-test"));
            return result.isSuccess() ? null : result.getErrorMessage();
        } catch (final RuntimeException refused) {
            return refused.getMessage();
        }
    }

    @Test
    public void everyBatchOfADefaultPipeIsLoadedByTheSameShortStatement() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.T (ID NUMBER(10,0), NAME VARCHAR, NOTE VARCHAR DEFAULT 'dflt')");
        final String first = open("T-STREAMING", "C");
        final String second = append("T-STREAMING", "C", first, "1",
            "{\"id\":1,\"name\":\"" + pad('a', 20_000) + "\"}", "{\"id\":2,\"name\":\"b\"}");
        final String third = append("T-STREAMING", "C", second, "2",
            "{\"id\":3,\"name\":\"" + pad('c', 30_000) + "\"}");
        final String load = "INSERT INTO \"SDB\".\"PUBLIC\".\"T\" (\"ID\", \"NAME\") SELECT GET($1, 'ID')::NUMBER(10,0),"
            + " GET($1, 'NAME')::VARCHAR(16777216) FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))";
        // The channel's opening runs the load for no row; each batch runs it for its rows.
        assertEquals(Arrays.asList(load, load, load), loads());

        // Rows that name the defaulted column are loaded by a statement of their own, again the same for each batch.
        append("T-STREAMING", "C", third, "3", "{\"id\":4,\"note\":\"own\"}", "{\"id\":5}");
        final String withNote = "INSERT INTO \"SDB\".\"PUBLIC\".\"T\" (\"ID\", \"NAME\", \"NOTE\") SELECT GET($1,"
            + " 'ID')::NUMBER(10,0), GET($1, 'NAME')::VARCHAR(16777216), GET($1, 'NOTE')::VARCHAR(16777216) FROM"
            + " TABLE(DATA_SOURCE(TYPE => 'STREAMING'))";
        final List<String> all = loads();
        assertEquals(5, all.size(), all.toString());
        assertTrue(all.subList(3, 5).contains(load) && all.subList(3, 5).contains(withNote), all.toString());
        assertTrue(longestText() < 400, "no statement holds a row: the longest text is " + longestText());

        assertEquals(Arrays.asList("1|20000|dflt", "2|1|dflt", "3|30000|dflt", "4|NULL|own", "5|NULL|dflt"),
            rows("SELECT ID, LENGTH(NAME), NOTE FROM SDB.PUBLIC.T ORDER BY ID"));
    }

    @Test
    public void everyBatchOfANamedPipeIsLoadedByThePipesOwnSelectOverTheSource() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.N (ID NUMBER, AT TIMESTAMP_NTZ, D DATE, NAME VARCHAR)",
            """
            CREATE OR REPLACE PIPE SDB.PUBLIC.NP AS COPY INTO SDB.PUBLIC.N (ID, AT, D, NAME)
              FROM (SELECT src.$1:id::NUMBER, $1:"at"::TIMESTAMP_NTZ, $1:d::DATE, UPPER($1:name::VARCHAR)
                      FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')) AS src)""");
        final String first = open("NP", "C");
        final String second = append("NP", "C", first, "1",
            "{\"id\":1,\"at\":\"2026-01-02T03:04:05\",\"d\":\"2026-01-02\",\"name\":\"" + pad('n', 10_000) + "\"}");
        append("NP", "C", second, "2", "{\"id\":2,\"at\":\"2026-02-03T04:05:06\",\"d\":\"2026-02-03\",\"name\":\"b\"}");
        final String load = "INSERT INTO SDB.PUBLIC.N (ID, AT, D, NAME) SELECT src.$1:id::NUMBER,"
            + " $1:\"at\"::TIMESTAMP_NTZ, $1:d::DATE, UPPER($1:name::VARCHAR) FROM"
            + " TABLE(DATA_SOURCE(TYPE => 'STREAMING')) AS src";
        assertEquals(Arrays.asList(load, load, load), loads());
        assertTrue(longestText() < 400, "no statement holds a row: the longest text is " + longestText());
        assertEquals(Arrays.asList("1|2026-01-02 03:04:05.000|2026-01-02|10000", "2|2026-02-03 04:05:06.000|2026-02-03|1"),
            rows("SELECT ID, AT::VARCHAR, D::VARCHAR, LENGTH(NAME) FROM SDB.PUBLIC.N ORDER BY ID"));
    }

    @Test
    public void theStreamingSourceIsNoTableFunctionAClientCanCall() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.U (ID NUMBER)");
        final String unknown = refusalOf("SELECT * FROM TABLE(NO_SUCH_SOURCE(TYPE => 'STREAMING'))");
        assertEquals(unknown.replace("NO_SUCH_SOURCE", "DATA_SOURCE"),
            refusalOf("SELECT * FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))"));
        final String token = open("U-STREAMING", "C");
        append("U-STREAMING", "C", token, "1", "{\"id\":1}");
        // After a batch was loaded the source is as unknown as before it, to a query and to a load.
        assertEquals(unknown.replace("NO_SUCH_SOURCE", "DATA_SOURCE"),
            refusalOf("SELECT * FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))"));
        assertEquals(unknown.replace("NO_SUCH_SOURCE", "DATA_SOURCE"), refusalOf(
            "INSERT INTO SDB.PUBLIC.U (ID) SELECT GET($1, 'ID')::NUMBER FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))"));
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.U"));
    }

    @Test
    public void aBatchIsTheSourcesOnlyWhileItIsHandedOver() {
        final List<Object> none = Collections.emptyList();
        assertNull(StreamedBatch.read("DATA_SOURCE", null));
        StreamedBatch.handOver(StreamedBatch.of(none));
        try {
            // A call with no arguments is not the streaming source, whatever is handed over.
            assertNull(StreamedBatch.read("DATA_SOURCE", null));
        } finally {
            StreamedBatch.release();
        }
        assertFalse(StreamedBatch.of(none).getColumns().isEmpty());
        assertEquals("COLUMN1", StreamedBatch.of(none).getColumns().get(0).getName());
    }

    @Test
    public void aBatchOfSeveralStatementsWithRowsAtFaultLoadsTheOthers() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.B (ID NUMBER(10,0) NOT NULL, PAD VARCHAR(40),"
            + " SEQ NUMBER AUTOINCREMENT START 1 INCREMENT 1)");
        final String token = open("B-STREAMING", "C");
        final int rows = 3 * StreamingLoader.STATEMENT_ROWS + 7;
        final String[] batch = new String[rows];
        for (int i = 0; i < rows; i++) {
            final boolean bad = i % 1001 == 500;
            batch[i] = bad ? "{\"pad\":\"no id " + i + "\"}" : "{\"id\":" + i + ",\"pad\":\"p" + i + "\"}";
        }
        append("B-STREAMING", "C", token, "1", batch);
        assertEquals(Arrays.asList((rows - 3) + "|" + (rows - 3)),
            rows("SELECT COUNT(*), COUNT(DISTINCT SEQ) FROM SDB.PUBLIC.B"));
        assertEquals(Arrays.asList("0"), rows("SELECT COUNT(*) FROM SDB.PUBLIC.B WHERE PAD <> 'p' || ID"));
        final JsonNode status = status("B-STREAMING", "C");
        assertEquals(rows, status.path("rows_parsed").asLong());
        assertEquals(rows - 3, status.path("rows_inserted").asLong());
        assertEquals(3L, status.path("rows_error_count").asLong());
        assertEquals("DML operation to table SDB.PUBLIC.B failed on column ID with error: NULL result in a"
            + " non-nullable column", status.path("last_error_message").asString());
        assertTrue(longestText() < 400, "no statement holds a row: the longest text is " + longestText());
    }
}
