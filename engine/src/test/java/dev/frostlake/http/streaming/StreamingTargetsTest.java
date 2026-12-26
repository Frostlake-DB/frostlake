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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A batch is an INSERT like any other to what reads the table: a stream over it sees the rows, a dynamic table over
 * it takes them at its refresh, and two channels write one table side by side.
 */
public class StreamingTargetsTest extends StreamingEndpointTestBase {

    /** Whether the server's engine computes writes beside one another. */
    private boolean parallelWrites;

    @Override
    protected EngineConfig config() {
        final EngineConfig config = super.config();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return config;
    }

    @Test
    public void aStreamOverTheTableSeesTheRowsOfABatch() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.S (ID NUMBER, NAME VARCHAR)",
            "CREATE OR REPLACE STREAM SDB.PUBLIC.S_CHANGES ON TABLE SDB.PUBLIC.S");
        final String token = open("S-STREAMING", "C");
        assertEquals(Arrays.asList("false"), rows("SELECT SYSTEM$STREAM_HAS_DATA('SDB.PUBLIC.S_CHANGES')"));
        append("S-STREAMING", "C", token, "2", "{\"id\":1,\"name\":\"a\"}", "{\"id\":2,\"name\":\"b\"}");
        assertEquals(Arrays.asList("1|a|INSERT|false", "2|b|INSERT|false"),
            rows("SELECT ID, NAME, METADATA$ACTION, METADATA$ISUPDATE FROM SDB.PUBLIC.S_CHANGES ORDER BY ID"));
    }

    @Test
    public void aDynamicTableOverTheTableTakesTheRowsAtItsRefresh() throws Exception {
        sql("CREATE WAREHOUSE IF NOT EXISTS STREAMING_WH",
            "CREATE OR REPLACE TABLE SDB.PUBLIC.RAW (ID NUMBER, AMOUNT NUMBER)",
            "CREATE OR REPLACE DYNAMIC TABLE SDB.PUBLIC.TOTALS TARGET_LAG = '1 hour' WAREHOUSE = STREAMING_WH"
                + " AS SELECT COUNT(*) AS N, SUM(AMOUNT) AS TOTAL FROM SDB.PUBLIC.RAW");
        final String token = open("RAW-STREAMING", "C");
        append("RAW-STREAMING", "C", token, "2", "{\"id\":1,\"amount\":10}", "{\"id\":2,\"amount\":32}");
        sql("ALTER DYNAMIC TABLE SDB.PUBLIC.TOTALS REFRESH");
        assertEquals(Arrays.asList("2|42"), rows("SELECT N, TOTAL FROM SDB.PUBLIC.TOTALS"));
    }

    @Test
    public void twoChannelsWriteOneTableSideBySide() throws Exception {
        writeFromTwoChannels();
    }

    @Test
    public void twoChannelsWriteOneTableSideBySideWhereWritesRunInParallel() throws Exception {
        stopServer();
        parallelWrites = true;
        startServer();
        writeFromTwoChannels();
    }

    private void writeFromTwoChannels() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.SHARED (ID NUMBER, CHANNEL VARCHAR)",
            "CREATE OR REPLACE STREAM SDB.PUBLIC.SHARED_CHANGES ON TABLE SDB.PUBLIC.SHARED");
        final int batches = 20;
        final int rowsABatch = 25;
        final ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            final List<Future<String>> writers = new ArrayList<>();
            for (final String channel : new String[] {"LEFT", "RIGHT"}) {
                final String first = open("SHARED-STREAMING", channel);
                writers.add(pool.submit(new Callable<String>() {
                    @Override
                    public String call() throws Exception {
                        String token = first;
                        for (int batch = 0; batch < batches; batch++) {
                            final String[] rows = new String[rowsABatch];
                            for (int row = 0; row < rowsABatch; row++) {
                                rows[row] = "{\"id\":" + (batch * rowsABatch + row) + ",\"channel\":\"" + channel
                                    + "\"}";
                            }
                            token = append("SHARED-STREAMING", channel, token, String.valueOf(batch), rows);
                        }
                        return token;
                    }
                }));
            }
            for (final Future<String> writer : writers) {
                writer.get();
            }
        } finally {
            pool.shutdownNow();
        }
        final int rowsAChannel = batches * rowsABatch;
        assertEquals(Arrays.asList("LEFT|" + rowsAChannel + "|" + rowsAChannel,
            "RIGHT|" + rowsAChannel + "|" + rowsAChannel),
            rows("SELECT CHANNEL, COUNT(*), COUNT(DISTINCT ID) FROM SDB.PUBLIC.SHARED GROUP BY CHANNEL ORDER BY 1"));
        assertEquals(Arrays.asList(String.valueOf(2 * rowsAChannel)),
            rows("SELECT COUNT(*) FROM SDB.PUBLIC.SHARED_CHANGES"));
        for (final String channel : new String[] {"LEFT", "RIGHT"}) {
            final JsonNode status = status("SHARED-STREAMING", channel);
            assertEquals(rowsAChannel, status.path("rows_inserted").asLong(), status.toString());
            assertEquals(String.valueOf(batches - 1), status.path("last_committed_offset_token").asString());
        }
    }

}
