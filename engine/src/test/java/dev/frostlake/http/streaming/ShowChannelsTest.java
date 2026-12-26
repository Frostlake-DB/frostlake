/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.http.streaming;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SHOW CHANNELS lists the channels clients stream rows by, in the documented scopes: a channel of a table's default
 * pipe under the table, any other under its pipe. A channel goes with its table: it is listed no more once the table is
 * dropped or replaced, and one opened under its name afterwards starts without an offset token.
 */
public class ShowChannelsTest extends StreamingEndpointTestBase {

    private static final String CELLS = " ->> SELECT \"name\", \"database_name\", \"schema_name\", \"table_name\","
        + " \"client_sequencer\", \"row_sequencer\", \"offset_token\", \"parent_name\", \"parent_domain\" FROM $1";
    private static final String NAMES = " ->> SELECT \"name\" FROM $1";

    @BeforeEach
    public void createTables() {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.T (ID NUMBER)", "CREATE OR REPLACE TABLE SDB.PUBLIC.OTHER (ID NUMBER)",
            "CREATE OR REPLACE PIPE SDB.PUBLIC.P AS COPY INTO SDB.PUBLIC.OTHER FROM (SELECT $1:id FROM"
                + " TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
    }

    @Test
    public void theChannelsOfAScopeAreListed() throws Exception {
        assertEquals(Collections.emptyList(), rows("SHOW CHANNELS IN ACCOUNT"));
        final String token = open("T-STREAMING", "CH1");
        append("T-STREAMING", "CH1", token, "7", "{\"id\":1}");
        open("T-STREAMING", "CH2");
        open("P", "CH3");
        assertEquals(Arrays.asList("CH1|SDB|PUBLIC|T|1|1|7|T|TABLE", "CH2|SDB|PUBLIC|T|1|0|NULL|T|TABLE",
            "CH3|SDB|PUBLIC|OTHER|1|0|NULL|P|PIPE"), rows("SHOW CHANNELS IN ACCOUNT" + CELLS));
        assertEquals(Arrays.asList("CH1", "CH2", "CH3"), rows("SHOW CHANNELS IN DATABASE SDB" + NAMES));
        assertEquals(Arrays.asList("CH1", "CH2", "CH3"), rows("SHOW CHANNELS IN SCHEMA SDB.PUBLIC" + NAMES));
        assertEquals(Arrays.asList("CH2"), rows("SHOW CHANNELS LIKE '%2' IN SCHEMA SDB.PUBLIC" + NAMES));
        assertEquals(Arrays.asList("CH1", "CH2"), rows("SHOW CHANNELS IN TABLE SDB.PUBLIC.T" + NAMES));
        assertEquals(Arrays.asList("CH3"), rows("SHOW CHANNELS IN TABLE SDB.PUBLIC.OTHER" + NAMES));
        assertEquals(Arrays.asList("CH3"), rows("SHOW CHANNELS IN PIPE SDB.PUBLIC.P" + NAMES));
        assertEquals(200, send("DELETE", PIPES + "T-STREAMING/channels/CH1", JSON, "{}").statusCode());
        assertEquals(Arrays.asList("CH2"), rows("SHOW CHANNELS IN TABLE SDB.PUBLIC.T" + NAMES));
    }

    @Test
    public void aChannelGoesWithItsTable() throws Exception {
        append("T-STREAMING", "CH", open("T-STREAMING", "CH"), "7", "{\"id\":1}");
        sql("DROP TABLE SDB.PUBLIC.T");
        assertEquals(Collections.emptyList(), rows("SHOW CHANNELS IN ACCOUNT"));
        // The table brought back is the one it was, and so is its channel.
        sql("UNDROP TABLE SDB.PUBLIC.T");
        assertEquals(Arrays.asList("CH"), rows("SHOW CHANNELS IN ACCOUNT" + NAMES));
        open("T-STREAMING", "CH");
        assertEquals("7", status("T-STREAMING", "CH").path("last_committed_offset_token").asString());
        waitForTheNextMillisecond();
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.T (ID NUMBER)");
        assertEquals(Collections.emptyList(), rows("SHOW CHANNELS IN ACCOUNT"));
        final String fresh = open("T-STREAMING", "CH");
        assertTrue(status("T-STREAMING", "CH").path("last_committed_offset_token").isNull());
        append("T-STREAMING", "CH", fresh, "1", "{\"id\":1}");
        assertEquals(Arrays.asList("CH|SDB|PUBLIC|T|1|1|1|T|TABLE"), rows("SHOW CHANNELS IN ACCOUNT" + CELLS));
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.T"));
    }

    /** A channel and a table made in one millisecond are not told apart, which only a test is quick enough for. */
    private static void waitForTheNextMillisecond() {
        final long now = System.currentTimeMillis();
        while (System.currentTimeMillis() == now) {
            Thread.onSpinWait();
        }
    }
}
