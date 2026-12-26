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
import dev.frostlake.metastore.QueryHistory;

import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * How many times a streaming request waits for the engine: once for a batch, whichever pipe it goes through and
 * whoever sends it, since the statement that loads it lets the request in, looks its pipe up and places its
 * session under what it holds, and the request's session ends without the engine. Counted by the engine's own
 * count of the threads that asked for it holding nothing, read around each call. Each case runs where requests
 * take the engine alone to write and where they compute their writes beside each other.
 */
public class StreamingOneWaitTest extends StreamingEndpointTestBase {

    private static final String PASSWORD = "Right-Passw0rd-123";

    /** Whether the server's engine computes writes beside one another. */
    private boolean parallelWrites;
    /** Whether the server asks for a sign-in. */
    private boolean signIn;

    @Override
    protected EngineConfig config() {
        final EngineConfig config = super.config();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        if (signIn) {
            config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "password");
        }
        return config;
    }

    private void restart(final boolean parallel, final boolean asksForSignIn) throws Exception {
        stopServer();
        parallelWrites = parallel;
        signIn = asksForSignIn;
        startServer();
    }

    private long asks() {
        return server.getEngine().engineAsks();
    }

    private static String basic(final String user, final String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    /** A token in a JWT's three parts whose scope claim asks for a role; nobody signed it. */
    private static String jwtFor(final String role) {
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"typ\":\"JWT\",\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(("{\"iss\":\"ACCT.USER.SHA256:x\",\"sub\":\"ACCT.USER\",\"scp\":\"session:role:"
                + role + "\"}").getBytes(StandardCharsets.UTF_8)) + ".c2lnbmF0dXJl";
    }

    /** The texts the query history lists that are a batch's load, oldest first, each with the rows it loaded. */
    private List<String> loads() {
        final List<String> texts = new ArrayList<>();
        for (final QueryHistory statement : server.getEngine().getEngine().getExecutor().getQueryHistoryTracker()
                .getAllHistory()) {
            if (statement.getQueryText() != null && statement.getQueryText().startsWith("INSERT INTO")) {
                texts.add(statement.getRowsInserted() + " by " + statement.getQueryText());
            }
        }
        return texts;
    }

    /**
     * The texts the query history lists that are what a request sends to be let in, to find its pipe or to place its
     * session, each spelled as the endpoint spells it.
     */
    private List<String> plumbing() {
        final List<String> texts = new ArrayList<>();
        for (final QueryHistory statement : server.getEngine().getEngine().getExecutor().getQueryHistoryTracker()
                .getAllHistory()) {
            final String text = statement.getQueryText() == null ? "" : statement.getQueryText();
            if (text.startsWith("SHOW PIPES") || text.startsWith("DESCRIBE TABLE")
                    || text.startsWith("USE SCHEMA \"") || text.startsWith("USE ROLE IDENTIFIER")) {
                texts.add(text);
            }
        }
        return texts;
    }

    private void aBatchWaitsOnce() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.ONE (ID NUMBER, NAME VARCHAR, SEEN TIMESTAMP_NTZ,"
                + " NOTE VARCHAR DEFAULT 'dflt')",
            "CREATE SCHEMA IF NOT EXISTS SDB.PIPED",
            "CREATE OR REPLACE TABLE SDB.PIPED.TARGET (COL1 VARCHAR, COL2 NUMBER)",
            "USE SCHEMA SDB.PIPED",
            """
            CREATE OR REPLACE PIPE SDB.PIPED.P AS COPY INTO TARGET (COL1, COL2)
              FROM (SELECT UPPER($1:a::STRING), $1:b::NUMBER * 2 FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))""",
            "USE SCHEMA SDB.PUBLIC");
        // A pipe nobody found before is looked up, and then the load is run for no row.
        long before = asks();
        String token = open("ONE-STREAMING", "C");
        assertEquals(2L, asks() - before, "the first open of a pipe looks it up, then runs its load");
        before = asks();
        final String second = open("ONE-STREAMING", "D");
        assertEquals(1L, asks() - before, "an open of a pipe found before waits once");
        for (int batch = 1; batch <= 3; batch++) {
            before = asks();
            token = append("ONE-STREAMING", "C", token, String.valueOf(batch),
                "{\"id\":" + batch + ",\"name\":\"n" + batch + "\",\"seen\":\"2026-01-02T03:04:05\"}",
                "{\"id\":" + (batch + 10) + ",\"name\":null}");
            assertEquals(1L, asks() - before, "batch " + batch + " of a default pipe waits once");
        }
        before = asks();
        append("ONE-STREAMING", "D", second, "1", "{\"id\":99}");
        assertEquals(1L, asks() - before, "another channel's batch waits once");
        assertEquals(Arrays.asList("1|n1|2026-01-02 03:04:05.000|dflt", "2|n2|2026-01-02 03:04:05.000|dflt",
            "3|n3|2026-01-02 03:04:05.000|dflt", "11|NULL|NULL|dflt", "12|NULL|NULL|dflt", "13|NULL|NULL|dflt",
            "99|NULL|NULL|dflt"), rows("SELECT ID, NAME, SEEN::VARCHAR, NOTE FROM SDB.PUBLIC.ONE ORDER BY ID"));

        // A pipe of its own reads its names in its schema: the session is placed there under the same wait.
        final String pipes = "/v2/streaming/databases/sdb/schemas/piped/pipes/";
        final String data = "/v2/streaming/data/databases/sdb/schemas/piped/pipes/";
        before = asks();
        final HttpResponse<String> opened = send("PUT", pipes + "P/channels/C", JSON, "{}");
        assertEquals(200, opened.statusCode(), opened.body());
        assertEquals(2L, asks() - before);
        String named = json(opened).path("next_continuation_token").asString();
        for (int batch = 1; batch <= 2; batch++) {
            before = asks();
            final HttpResponse<String> appended = send("POST", data + "P/channels/C/rows?continuationToken=" + named,
                NDJSON, "{\"a\":\"x" + batch + "\",\"b\":" + batch + "}\n");
            assertEquals(200, appended.statusCode(), appended.body());
            assertEquals(1L, asks() - before, "batch " + batch + " of a pipe of its own waits once");
            named = json(appended).path("next_continuation_token").asString();
        }
        assertEquals(Arrays.asList("X1|2", "X2|4"), rows("SELECT COL1, COL2 FROM SDB.PIPED.TARGET ORDER BY COL2"));

        // The channel that is never opened: its pipe is looked up before the channel is there, once.
        before = asks();
        assertEquals(200, send("POST", "/v2/streaming/data/databases/sdb/schemas/public/tables/one/rows", NDJSON,
            "{\"id\":500}\n").statusCode());
        assertEquals(2L, asks() - before);
        before = asks();
        assertEquals(200, send("POST", "/v2/streaming/data/databases/sdb/schemas/public/tables/one/rows", NDJSON,
            "{\"id\":501}\n").statusCode());
        assertEquals(1L, asks() - before, "a batch to the channel that is never opened waits once");

        // What reads a channel's state, or a pipe, alone.
        before = asks();
        assertEquals("3", status("ONE-STREAMING", "C").path("last_committed_offset_token").asString());
        assertEquals(0L, asks() - before, "a status reads nothing of the engine");
        before = asks();
        assertEquals(200, send("POST", PIPES + "ONE-STREAMING:pipe-info", JSON, "{}").statusCode());
        assertEquals(1L, asks() - before, "what a client asks of a pipe as it starts looks the pipe up once");
        before = asks();
        assertEquals(200, send("DELETE", PIPES + "ONE-STREAMING/channels/D", null, null).statusCode());
        assertEquals(0L, asks() - before, "a drop reads nothing of the engine");

        // What a request ran to find its pipe is none of the engine's statements.
        assertEquals(new ArrayList<String>(), plumbing());
    }

    @Test
    public void aBatchWaitsForTheEngineOnce() throws Exception {
        aBatchWaitsOnce();
    }

    @Test
    public void aBatchWaitsForTheEngineOnceWhereWritesRunInParallel() throws Exception {
        restart(true, false);
        aBatchWaitsOnce();
    }

    private void aLargeBatchIsOneStatement() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.MANY (ID NUMBER, PAD VARCHAR)");
        final String token = open("MANY-STREAMING", "C");
        final StringBuilder body = new StringBuilder();
        for (int i = 1; i <= 2500; i++) {
            body.append("{\"id\":").append(i).append(",\"pad\":\"row ").append(i).append("\"}\n");
        }
        final long before = asks();
        final HttpResponse<String> appended = send("POST", DATA + "MANY-STREAMING/channels/C/rows?continuationToken="
            + token + "&offsetToken=2500", NDJSON, body.toString());
        assertEquals(200, appended.statusCode(), appended.body());
        assertEquals(1L, asks() - before, "a batch of any size waits once");
        assertEquals(Arrays.asList("2500|3126250"), rows("SELECT COUNT(*), SUM(ID) FROM SDB.PUBLIC.MANY"));
        assertEquals(Arrays.asList("0 by INSERT INTO \"SDB\".\"PUBLIC\".\"MANY\" (\"ID\", \"PAD\") SELECT"
            + " GET($1, 'ID')::NUMBER(38,0), GET($1, 'PAD')::VARCHAR(16777216) FROM"
            + " TABLE(DATA_SOURCE(TYPE => 'STREAMING'))",
            "2500 by INSERT INTO \"SDB\".\"PUBLIC\".\"MANY\" (\"ID\", \"PAD\") SELECT"
            + " GET($1, 'ID')::NUMBER(38,0), GET($1, 'PAD')::VARCHAR(16777216) FROM"
            + " TABLE(DATA_SOURCE(TYPE => 'STREAMING'))"), loads());
        assertEquals(2500L, status("MANY-STREAMING", "C").path("rows_inserted").asLong());
    }

    @Test
    public void aBatchOfThousandsOfRowsIsOneStatement() throws Exception {
        aLargeBatchIsOneStatement();
    }

    @Test
    public void aBatchOfThousandsOfRowsIsOneStatementWhereWritesRunInParallel() throws Exception {
        restart(true, false);
        aLargeBatchIsOneStatement();
    }

    private void aChangedPipeIsReadForAgain() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.CHANGING (ID NUMBER)");
        String token = append("CHANGING-STREAMING", "C", open("CHANGING-STREAMING", "C"), "1", "{\"id\":1}");
        sql("ALTER TABLE SDB.PUBLIC.CHANGING ADD COLUMN MORE VARCHAR");
        long before = asks();
        token = append("CHANGING-STREAMING", "C", token, "2", "{\"id\":2,\"more\":\"m\"}");
        // The load that found the table changed ran nothing; the rows were read again and loaded.
        assertEquals(2L, asks() - before);
        before = asks();
        append("CHANGING-STREAMING", "C", token, "3", "{\"id\":3,\"more\":\"n\"}");
        assertEquals(1L, asks() - before, "the pipe as it was found is what the next batch is read for");
        assertEquals(Arrays.asList("1|NULL", "2|m", "3|n"), rows("SELECT ID, MORE FROM SDB.PUBLIC.CHANGING ORDER BY ID"));
        assertEquals(3L, status("CHANGING-STREAMING", "C").path("rows_inserted").asLong());
        // Every load ran once: the one that found the table changed is none.
        assertEquals(Arrays.asList(
            "0 by INSERT INTO \"SDB\".\"PUBLIC\".\"CHANGING\" (\"ID\") SELECT GET($1, 'ID')::NUMBER(38,0) FROM"
                + " TABLE(DATA_SOURCE(TYPE => 'STREAMING'))",
            "1 by INSERT INTO \"SDB\".\"PUBLIC\".\"CHANGING\" (\"ID\") SELECT GET($1, 'ID')::NUMBER(38,0) FROM"
                + " TABLE(DATA_SOURCE(TYPE => 'STREAMING'))",
            "1 by INSERT INTO \"SDB\".\"PUBLIC\".\"CHANGING\" (\"ID\", \"MORE\") SELECT GET($1, 'ID')::NUMBER(38,0),"
                + " GET($1, 'MORE')::VARCHAR(16777216) FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))",
            "1 by INSERT INTO \"SDB\".\"PUBLIC\".\"CHANGING\" (\"ID\", \"MORE\") SELECT GET($1, 'ID')::NUMBER(38,0),"
                + " GET($1, 'MORE')::VARCHAR(16777216) FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING'))"), loads());
    }

    @Test
    public void aBatchThatFindsItsPipeChangedReadsItsRowsAgain() throws Exception {
        aChangedPipeIsReadForAgain();
    }

    @Test
    public void aBatchThatFindsItsPipeChangedReadsItsRowsAgainWhereWritesRunInParallel() throws Exception {
        restart(true, false);
        aChangedPipeIsReadForAgain();
    }

    private void aBatchWithARowAtFaultCommitsTheOthers() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.FAULTY (ID NUMBER NOT NULL, NAME VARCHAR)");
        final String token = open("FAULTY-STREAMING", "C");
        final long before = asks();
        append("FAULTY-STREAMING", "C", token, "2", "{\"id\":1,\"name\":\"kept\"}", "{\"name\":\"no id\"}");
        // The load of both rows, which fails; then a transaction: its BEGIN, each row alone, its COMMIT.
        assertEquals(5L, asks() - before);
        assertEquals(Arrays.asList("1|kept"), rows("SELECT ID, NAME FROM SDB.PUBLIC.FAULTY"));
        assertEquals(1L, status("FAULTY-STREAMING", "C").path("rows_error_count").asLong());
        assertEquals(1L, status("FAULTY-STREAMING", "C").path("rows_inserted").asLong());
    }

    @Test
    public void aBatchWithARowAtFaultIsLoadedInATransaction() throws Exception {
        aBatchWithARowAtFaultCommitsTheOthers();
    }

    @Test
    public void aBatchWithARowAtFaultIsLoadedInATransactionWhereWritesRunInParallel() throws Exception {
        restart(true, false);
        aBatchWithARowAtFaultCommitsTheOthers();
    }

    private void aRoleAndASignInAreJudgedUnderTheSameWait(final boolean parallel) throws Exception {
        restart(parallel, true);
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.OPEN_T (ID NUMBER)",
            "CREATE ROLE IF NOT EXISTS WRITER",
            "GRANT USAGE ON DATABASE SDB TO ROLE WRITER",
            "GRANT USAGE ON SCHEMA SDB.PUBLIC TO ROLE WRITER",
            "GRANT INSERT ON TABLE SDB.PUBLIC.OPEN_T TO ROLE WRITER",
            "GRANT ROLE WRITER TO ROLE SYSADMIN",
            "CREATE USER IF NOT EXISTS ALICE PASSWORD = '" + PASSWORD + "' DEFAULT_ROLE = PUBLIC",
            "GRANT ROLE WRITER TO USER ALICE");
        final String alice = basic("ALICE", PASSWORD);
        // The scoped token carries the user and the role the exchange asked for.
        long before = asks();
        final HttpResponse<String> exchanged = send("POST", "/oauth/token", "application/x-www-form-urlencoded",
            "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&scope=localhost+session%3Arole%3AWRITER",
            "Authorization", alice);
        assertEquals(200, exchanged.statusCode(), exchanged.body());
        assertEquals(1L, asks() - before, "the user and the role are judged under one wait");
        final String scoped = "Bearer " + exchanged.body();
        final HttpResponse<String> opened = send("PUT", PIPES + "OPEN_T-STREAMING/channels/C", JSON, "{}",
            "Authorization", scoped);
        assertEquals(200, opened.statusCode(), opened.body());
        String token = json(opened).path("next_continuation_token").asString();
        for (int batch = 1; batch <= 2; batch++) {
            before = asks();
            final HttpResponse<String> appended = send("POST", DATA + "OPEN_T-STREAMING/channels/C/rows"
                + "?continuationToken=" + token, NDJSON, "{\"id\":" + batch + "}\n", "Authorization", scoped);
            assertEquals(200, appended.statusCode(), appended.body());
            assertEquals(1L, asks() - before, "the sign-in, the role and the load of batch " + batch
                + " wait once together");
            token = json(appended).path("next_continuation_token").asString();
        }
        assertEquals(Arrays.asList("1", "2"), rows("SELECT ID FROM SDB.PUBLIC.OPEN_T ORDER BY ID"));
        before = asks();
        final HttpResponse<String> status = send("POST", PIPES + "OPEN_T-STREAMING:bulk-channel-status", JSON,
            "{\"channel_names\":[\"C\"]}", "Authorization", scoped);
        assertEquals(2L, json(status).path("channel_statuses").path("C").path("rows_inserted").asLong());
        assertEquals(1L, asks() - before, "a status on a server that asks for a sign-in judges it once");
    }

    @Test
    public void aSignInAndARoleAreJudgedUnderTheLoadsWait() throws Exception {
        aRoleAndASignInAreJudgedUnderTheSameWait(false);
    }

    @Test
    public void aSignInAndARoleAreJudgedUnderTheLoadsWaitWhereWritesRunInParallel() throws Exception {
        aRoleAndASignInAreJudgedUnderTheSameWait(true);
    }

    @Test
    public void aRoleATokenAsksForIsTakenUnderTheLoadsWait() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.ROLED (ID NUMBER)",
            "CREATE ROLE IF NOT EXISTS WRITER",
            "GRANT USAGE ON DATABASE SDB TO ROLE WRITER",
            "GRANT USAGE ON SCHEMA SDB.PUBLIC TO ROLE WRITER",
            "GRANT INSERT ON TABLE SDB.PUBLIC.ROLED TO ROLE WRITER",
            "GRANT ROLE WRITER TO ROLE SYSADMIN");
        final String writer = "Bearer " + jwtFor("WRITER");
        final HttpResponse<String> opened = send("PUT", PIPES + "ROLED-STREAMING/channels/C", JSON, "{}",
            "Authorization", writer);
        assertEquals(200, opened.statusCode(), opened.body());
        final long before = asks();
        final HttpResponse<String> appended = send("POST", DATA + "ROLED-STREAMING/channels/C/rows?continuationToken="
            + json(opened).path("next_continuation_token").asString() + "&requestId=r1", NDJSON, "{\"id\":1}\n",
            "Authorization", writer);
        assertEquals(200, appended.statusCode(), appended.body());
        assertEquals(1L, asks() - before);
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.ROLED"));
        String ranAs = null;
        for (final QueryHistory statement : server.getEngine().getEngine().getExecutor().getQueryHistoryTracker()
                .getAllHistory()) {
            if (statement.getQueryText() != null && statement.getQueryText().startsWith("INSERT INTO")
                    && statement.getRowsInserted() == 1L) {
                ranAs = statement.getRole();
            }
        }
        assertEquals("WRITER", ranAs, "the load ran under the role the token asked for");
    }
}
