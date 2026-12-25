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

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a batch meets when its pipe, its table or its role changed since the batch before it: the pipe is looked up
 * for every batch as the batch's role sees it, so the batch loads through the pipe as it is now, or is refused as
 * a first batch would be - and a channel whose pipe or table went says so until it is opened again. Each case
 * opens a channel, loads a batch, changes something and sends the next batch; what it is answered, what the
 * channel then says and what the table holds are told on one line. Each case runs where requests take the engine
 * alone to write and where they compute their writes beside each other.
 */
public class StreamingPipeChangesTest extends StreamingEndpointTestBase {

    private final List<String> told = new ArrayList<>();
    /** Whether the server's engine computes writes beside one another. */
    private boolean parallelWrites;

    @Override
    protected EngineConfig config() {
        final EngineConfig config = super.config();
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

    /** Sends a batch to a channel of a pipe in {@code SDB.PUBLIC} and says what came of it. */
    private String batch(final String pipe, final String token, final String authorization, final String... rows)
            throws Exception {
        final String path = DATA + pipe + "/channels/C/rows?continuationToken=" + token;
        final String body = String.join("\n", rows) + "\n";
        final HttpResponse<String> answered = authorization == null ? send("POST", path, NDJSON, body)
            : send("POST", path, NDJSON, body, "Authorization", authorization);
        final JsonNode answer = json(answered);
        final JsonNode status = status(pipe, "C");
        return answered.statusCode() + (answered.statusCode() == 200 ? ""
            : " " + answer.path("code").asString() + " " + answer.path("message").asString().replace('\n', ' '))
            + " / channel " + status.path("channel_status_code").asString() + " inserted "
            + status.path("rows_inserted").asLong() + " errors " + status.path("rows_error_count").asLong();
    }

    private void tell(final String what, final String outcome, final String query) {
        told.add(what + ": " + outcome + (query == null ? "" : " / " + rows(query)));
    }

    private String opened(final String pipe, final String authorization) throws Exception {
        final HttpResponse<String> opened = authorization == null ? send("PUT", PIPES + pipe + "/channels/C", JSON,
            "{}") : send("PUT", PIPES + pipe + "/channels/C", JSON, "{}", "Authorization", authorization);
        assertEquals(200, opened.statusCode(), opened.body());
        return json(opened).path("next_continuation_token").asString();
    }

    private String next(final String pipe, final String token, final String authorization, final String row)
            throws Exception {
        final String path = DATA + pipe + "/channels/C/rows?continuationToken=" + token;
        final HttpResponse<String> answered = authorization == null ? send("POST", path, NDJSON, row + "\n")
            : send("POST", path, NDJSON, row + "\n", "Authorization", authorization);
        assertEquals(200, answered.statusCode(), answered.body());
        return json(answered).path("next_continuation_token").asString();
    }

    @Test
    public void aPipeOfItsOwnThatChangedIsFoundAsItIsNow() throws Exception {
        aPipeOfItsOwnThatChangedIsFoundAsItIsNowInEitherMode();
    }

    @Test
    public void aPipeOfItsOwnThatChangedIsFoundAsItIsNowWhereWritesRunInParallel() throws Exception {
        stopServer();
        parallelWrites = true;
        startServer();
        aPipeOfItsOwnThatChangedIsFoundAsItIsNowInEitherMode();
    }

    private void aPipeOfItsOwnThatChangedIsFoundAsItIsNowInEitherMode() throws Exception {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.TARGET (A VARCHAR, B NUMBER)",
            "CREATE OR REPLACE TABLE SDB.PUBLIC.SECOND (A VARCHAR, B NUMBER)",
            "USE SCHEMA SDB.PUBLIC");
        final String first = "CREATE OR REPLACE PIPE SDB.PUBLIC.P AS COPY INTO TARGET (A, B) FROM (SELECT $1:a::STRING,"
            + " $1:b::NUMBER FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))";
        final String all = "SELECT 'T', A, B FROM SDB.PUBLIC.TARGET UNION ALL SELECT 'S', A, B FROM SDB.PUBLIC.SECOND"
            + " ORDER BY 1, 3";

        sql(first);
        String token = next("P", opened("P", null), null, "{\"a\":\"x\",\"b\":1}");
        sql(first);
        tell("replaced by the same definition", batch("P", token, null, "{\"a\":\"x\",\"b\":2}"), all);

        token = opened("P", null);
        sql("COMMENT ON PIPE SDB.PUBLIC.P IS 'altered'");
        tell("a comment set", batch("P", token, null, "{\"a\":\"x\",\"b\":3}"), all);

        token = opened("P", null);
        sql("CREATE OR REPLACE PIPE SDB.PUBLIC.P AS COPY INTO SECOND (B, A) FROM (SELECT s.$1:b::NUMBER * 10,"
            + " UPPER(s.$1:a::STRING) FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')) s)");
        tell("replaced by another projection and target", batch("P", token, null, "{\"a\":\"y\",\"b\":4}"), all);

        token = opened("P", null);
        sql("DROP TABLE SDB.PUBLIC.SECOND");
        tell("its target dropped", batch("P", token, null, "{\"a\":\"y\",\"b\":5}"), null);
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.SECOND (A VARCHAR, B NUMBER)");
        tell("its target made again, the same token", batch("P", token, null, "{\"a\":\"y\",\"b\":6}"), all);

        token = opened("P", null);
        sql("DROP PIPE SDB.PUBLIC.P");
        tell("dropped", batch("P", token, null, "{\"a\":\"z\",\"b\":7}"), all);
        sql(first);
        tell("made again, the same token", batch("P", token, null, "{\"a\":\"z\",\"b\":8}"), all);
        tell("opened again", batch("P", opened("P", null), null, "{\"a\":\"z\",\"b\":9}"), all);

        token = opened("P", null);
        sql("CREATE OR REPLACE STAGE SDB.PUBLIC.ST",
            "CREATE OR REPLACE PIPE SDB.PUBLIC.P AS COPY INTO SDB.PUBLIC.TARGET FROM @SDB.PUBLIC.ST");
        tell("replaced by a pipe over a stage", batch("P", token, null, "{\"a\":\"z\",\"b\":10}"), all);

        assertEquals(String.join("\n",
            "replaced by the same definition: 200 / channel SUCCESS inserted 2 errors 0 / [T|x|1, T|x|2]",
            "a comment set: 200 / channel SUCCESS inserted 3 errors 0 / [T|x|1, T|x|2, T|x|3]",
            "replaced by another projection and target: 200 / channel SUCCESS inserted 4 errors 0 / [S|Y|40,"
                + " T|x|1, T|x|2, T|x|3]",
            "its target dropped: 400 ERR_PIPE_STATEMENT_FAILED SQL compilation error: Table 'SECOND' does not"
                + " exist or not authorized. Your primary role SYSADMIN must have at least one privilege granted on"
                + " TABLE SECOND. / channel SUCCESS inserted 4 errors 0",
            "its target made again, the same token: 200 / channel SUCCESS inserted 5 errors 0 / [S|Y|60, T|x|1,"
                + " T|x|2, T|x|3]",
            "dropped: 404 ERR_PIPE_DOES_NOT_EXIST_OR_NOT_AUTHORIZED Pipe 'SDB.PUBLIC.P' does not exist or not"
                + " authorized. / channel ERR_PIPE_DOES_NOT_EXIST_OR_NOT_AUTHORIZED inserted 5 errors 0 / [S|Y|60,"
                + " T|x|1, T|x|2, T|x|3]",
            "made again, the same token: 200 / channel ERR_PIPE_DOES_NOT_EXIST_OR_NOT_AUTHORIZED inserted 6"
                + " errors 0 / [S|Y|60, T|x|1, T|x|2, T|x|3, T|z|8]",
            "opened again: 200 / channel SUCCESS inserted 7 errors 0 / [S|Y|60, T|x|1, T|x|2, T|x|3, T|z|8,"
                + " T|z|9]",
            "replaced by a pipe over a stage: 400 ERR_PIPE_NOT_STREAMING Pipe 'SDB.PUBLIC.P' does not load from"
                + " TABLE(DATA_SOURCE(TYPE => 'STREAMING')). / channel ERR_PIPE_NOT_STREAMING inserted 7 errors 0 /"
                + " [S|Y|60, T|x|1, T|x|2, T|x|3, T|z|8, T|z|9]"), String.join("\n", told));
    }

    @Test
    public void aDefaultPipeFollowsItsTablesColumns() throws Exception {
        aDefaultPipeFollowsItsTablesColumnsInEitherMode();
    }

    @Test
    public void aDefaultPipeFollowsItsTablesColumnsWhereWritesRunInParallel() throws Exception {
        stopServer();
        parallelWrites = true;
        startServer();
        aDefaultPipeFollowsItsTablesColumnsInEitherMode();
    }

    private void aDefaultPipeFollowsItsTablesColumnsInEitherMode() throws Exception {
        final String all = "SELECT * FROM SDB.PUBLIC.T ORDER BY 1";
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.T (ID NUMBER, NAME VARCHAR(5), NOTE VARCHAR DEFAULT 'dflt')");
        String token = next("T-STREAMING", opened("T-STREAMING", null), null, "{\"id\":1,\"name\":\"a\"}");

        sql("ALTER TABLE SDB.PUBLIC.T ADD COLUMN EXTRA NUMBER");
        tell("a column added", batch("T-STREAMING", token, null, "{\"id\":2,\"name\":\"b\",\"extra\":22}"), all);

        token = opened("T-STREAMING", null);
        sql("ALTER TABLE SDB.PUBLIC.T RENAME COLUMN EXTRA TO MORE");
        tell("a column renamed", batch("T-STREAMING", token, null,
            "{\"id\":3,\"name\":\"c\",\"extra\":33,\"more\":34}"), all);

        token = opened("T-STREAMING", null);
        sql("ALTER TABLE SDB.PUBLIC.T DROP COLUMN MORE");
        tell("a column dropped", batch("T-STREAMING", token, null, "{\"id\":4,\"name\":\"d\",\"more\":44}"), all);

        token = opened("T-STREAMING", null);
        tell("a text too long for its column", batch("T-STREAMING", token, null, "{\"id\":5,\"name\":\"longer\"}"),
            all);
        token = opened("T-STREAMING", null);
        sql("ALTER TABLE SDB.PUBLIC.T ALTER COLUMN NAME SET DATA TYPE VARCHAR(10)");
        tell("the column made wider", batch("T-STREAMING", token, null, "{\"id\":6,\"name\":\"longer\"}"), all);

        token = opened("T-STREAMING", null);
        sql("ALTER TABLE SDB.PUBLIC.T ALTER COLUMN NOTE DROP DEFAULT");
        tell("a default dropped", batch("T-STREAMING", token, null, "{\"id\":7}"), all);

        token = opened("T-STREAMING", null);
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.T (ID VARCHAR, OTHER BOOLEAN)");
        // The batch loads under the token issued before; opened again, the channel is one of the new table's.
        tell("replaced by a table of other columns", batch("T-STREAMING", token, null,
            "{\"id\":\"eight\",\"other\":true,\"name\":\"h\"}"), all);

        token = opened("T-STREAMING", null);
        sql("ALTER TABLE SDB.PUBLIC.T RENAME TO SDB.PUBLIC.T_MOVED");
        tell("renamed away", batch("T-STREAMING", token, null, "{\"id\":\"nine\"}"),
            "SELECT * FROM SDB.PUBLIC.T_MOVED ORDER BY 1");
        sql("ALTER TABLE SDB.PUBLIC.T_MOVED RENAME TO SDB.PUBLIC.T");
        tell("renamed back, the same token", batch("T-STREAMING", token, null, "{\"id\":\"ten\"}"), all);

        token = opened("T-STREAMING", null);
        sql("DROP TABLE SDB.PUBLIC.T");
        tell("dropped", batch("T-STREAMING", token, null, "{\"id\":\"eleven\"}"), null);
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.T (ID VARCHAR)");
        tell("made again, opened again", batch("T-STREAMING", opened("T-STREAMING", null), null,
            "{\"id\":\"twelve\"}"), all);

        // A pipe of the default pipe's name takes its place.
        token = opened("T-STREAMING", null);
        sql("CREATE OR REPLACE PIPE SDB.PUBLIC.\"T-STREAMING\" AS COPY INTO SDB.PUBLIC.T (ID) FROM (SELECT"
            + " $1:id::STRING || '!' FROM TABLE(DATA_SOURCE(TYPE => 'STREAMING')))");
        tell("a pipe made under the default pipe's name", batch("T-STREAMING", token, null, "{\"id\":\"thirteen\"}"),
            all);
        token = opened("T-STREAMING", null);
        sql("DROP PIPE SDB.PUBLIC.\"T-STREAMING\"");
        tell("that pipe dropped", batch("T-STREAMING", token, null, "{\"id\":\"fourteen\"}"), all);

        assertEquals(String.join("\n",
            "a column added: 200 / channel SUCCESS inserted 2 errors 0 / [1|a|dflt|NULL, 2|b|dflt|22]",
            "a column renamed: 200 / channel SUCCESS inserted 3 errors 0 / [1|a|dflt|NULL, 2|b|dflt|22,"
                + " 3|c|dflt|34]",
            "a column dropped: 200 / channel SUCCESS inserted 4 errors 0 / [1|a|dflt, 2|b|dflt, 3|c|dflt,"
                + " 4|d|dflt]",
            "a text too long for its column: 200 / channel SUCCESS inserted 4 errors 1 / [1|a|dflt, 2|b|dflt,"
                + " 3|c|dflt, 4|d|dflt]",
            "the column made wider: 200 / channel SUCCESS inserted 5 errors 1 / [1|a|dflt, 2|b|dflt, 3|c|dflt,"
                + " 4|d|dflt, 6|longer|dflt]",
            "a default dropped: 200 / channel SUCCESS inserted 6 errors 1 / [1|a|dflt, 2|b|dflt, 3|c|dflt,"
                + " 4|d|dflt, 6|longer|dflt, 7|NULL|NULL]",
            "replaced by a table of other columns: 200 / channel SUCCESS inserted 7 errors 1 / [eight|true]",
            "renamed away: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED Table 'SDB.PUBLIC.T' does not exist or"
                + " not authorized. / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED inserted 0 errors 0 /"
                + " [eight|true]",
            "renamed back, the same token: 200 / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED inserted 1"
                + " errors 0 / [eight|true, ten|NULL]",
            "dropped: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED Table 'SDB.PUBLIC.T' does not exist or not"
                + " authorized. / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED inserted 1 errors 0",
            "made again, opened again: 200 / channel SUCCESS inserted 1 errors 0 / [twelve]",
            "a pipe made under the default pipe's name: 200 / channel SUCCESS inserted 2 errors 0 / [thirteen!,"
                + " twelve]",
            "that pipe dropped: 200 / channel SUCCESS inserted 3 errors 0 / [fourteen, thirteen!, twelve]"), String.join("\n", told));
    }

    @Test
    public void aSchemaOrADatabaseThatWentIsToldToTheChannel() throws Exception {
        aSchemaOrADatabaseThatWentIsToldToTheChannelInEitherMode();
    }

    @Test
    public void aSchemaOrADatabaseThatWentIsToldToTheChannelWhereWritesRunInParallel() throws Exception {
        stopServer();
        parallelWrites = true;
        startServer();
        aSchemaOrADatabaseThatWentIsToldToTheChannelInEitherMode();
    }

    private void aSchemaOrADatabaseThatWentIsToldToTheChannelInEitherMode() throws Exception {
        sql("CREATE DATABASE IF NOT EXISTS GOING", "CREATE SCHEMA IF NOT EXISTS GOING.S",
            "CREATE OR REPLACE TABLE GOING.S.T (ID NUMBER)");
        final String pipes = "/v2/streaming/databases/going/schemas/s/pipes/T-STREAMING";
        final String data = "/v2/streaming/data/databases/going/schemas/s/pipes/T-STREAMING/channels/C/rows";
        HttpResponse<String> opened = send("PUT", pipes + "/channels/C", JSON, "{}");
        assertEquals(200, opened.statusCode(), opened.body());
        sql("DROP SCHEMA GOING.S");
        HttpResponse<String> answered = send("POST", data + "?continuationToken="
            + json(opened).path("next_continuation_token").asString(), NDJSON, "{\"id\":1}\n");
        told.add("schema dropped: " + answered.statusCode() + " " + json(answered).path("code").asString() + " "
            + json(answered).path("message").asString() + " / channel "
            + json(send("POST", pipes + ":bulk-channel-status", JSON, "{\"channel_names\":[\"C\"]}"))
                .path("channel_statuses").path("C").path("channel_status_code").asString());

        sql("CREATE SCHEMA GOING.S", "CREATE OR REPLACE TABLE GOING.S.T (ID NUMBER)");
        opened = send("PUT", pipes + "/channels/C", JSON, "{}");
        assertEquals(200, opened.statusCode(), opened.body());
        sql("DROP DATABASE GOING");
        answered = send("POST", data + "?continuationToken="
            + json(opened).path("next_continuation_token").asString(), NDJSON, "{\"id\":1}\n");
        told.add("database dropped: " + answered.statusCode() + " " + json(answered).path("code").asString() + " "
            + json(answered).path("message").asString() + " / channel "
            + json(send("POST", pipes + ":bulk-channel-status", JSON, "{\"channel_names\":[\"C\"]}"))
                .path("channel_statuses").path("C").path("channel_status_code").asString());

        // The channel that is never opened is there by its pipe alone, and is told nothing.
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.EL (ID NUMBER)");
        final String elastic = "/v2/streaming/data/databases/sdb/schemas/public/tables/el/rows";
        assertEquals(200, send("POST", elastic, NDJSON, "{\"id\":1}\n").statusCode());
        sql("DROP TABLE SDB.PUBLIC.EL");
        answered = send("POST", elastic, NDJSON, "{\"id\":2}\n");
        told.add("the table of the channel that is never opened dropped: " + answered.statusCode() + " "
            + json(answered).path("code").asString() + " " + json(answered).path("message").asString()
            + " / channel " + status("EL-STREAMING", "ELASTIC").path("channel_status_code").asString());
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.EL (ID NUMBER, MORE VARCHAR)");
        answered = send("POST", elastic, NDJSON, "{\"id\":3,\"more\":\"m\"}\n");
        told.add("made again with another column: " + answered.statusCode() + " / "
            + rows("SELECT * FROM SDB.PUBLIC.EL"));

        assertEquals(String.join("\n",
            "schema dropped: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED Table 'GOING.S.T' does not exist or not"
                + " authorized. / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "database dropped: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED Table 'GOING.S.T' does not exist or"
                + " not authorized. / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "the table of the channel that is never opened dropped: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED"
                + " Table 'SDB.PUBLIC.EL' does not exist or not authorized. / channel SUCCESS",
            "made again with another column: 200 / [3|m]"), String.join("\n", told));
    }

    @Test
    public void aRoleThatLostWhatItNeedsIsRefusedByTheNextBatch() throws Exception {
        aRoleThatLostWhatItNeedsIsRefusedByTheNextBatchInEitherMode();
    }

    @Test
    public void aRoleThatLostWhatItNeedsIsRefusedByTheNextBatchWhereWritesRunInParallel() throws Exception {
        stopServer();
        parallelWrites = true;
        startServer();
        aRoleThatLostWhatItNeedsIsRefusedByTheNextBatchInEitherMode();
    }

    private void aRoleThatLostWhatItNeedsIsRefusedByTheNextBatchInEitherMode() throws Exception {
        final String all = "SELECT ID FROM SDB.PUBLIC.R ORDER BY 1";
        final String writer = "Bearer " + jwtFor("WRITER");
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.R (ID NUMBER)",
            "CREATE ROLE IF NOT EXISTS WRITER",
            "GRANT USAGE ON DATABASE SDB TO ROLE WRITER",
            "GRANT USAGE ON SCHEMA SDB.PUBLIC TO ROLE WRITER",
            "GRANT INSERT, SELECT ON TABLE SDB.PUBLIC.R TO ROLE WRITER",
            "GRANT ROLE WRITER TO ROLE SYSADMIN");
        String token = next("R-STREAMING", opened("R-STREAMING", writer), writer, "{\"id\":1}");

        sql("REVOKE INSERT ON TABLE SDB.PUBLIC.R FROM ROLE WRITER");
        tell("INSERT revoked, SELECT kept", batch("R-STREAMING", token, writer, "{\"id\":2}"), all);
        sql("GRANT INSERT ON TABLE SDB.PUBLIC.R TO ROLE WRITER");
        tell("INSERT granted again, the same token", batch("R-STREAMING", token, writer, "{\"id\":3}"), all);

        token = opened("R-STREAMING", writer);
        sql("REVOKE INSERT, SELECT ON TABLE SDB.PUBLIC.R FROM ROLE WRITER");
        tell("every privilege on the table revoked", batch("R-STREAMING", token, writer, "{\"id\":4}"), all);
        sql("GRANT INSERT, SELECT ON TABLE SDB.PUBLIC.R TO ROLE WRITER");

        token = opened("R-STREAMING", writer);
        sql("REVOKE USAGE ON SCHEMA SDB.PUBLIC FROM ROLE WRITER");
        tell("USAGE on the schema revoked", batch("R-STREAMING", token, writer, "{\"id\":5}"), all);
        sql("GRANT USAGE ON SCHEMA SDB.PUBLIC TO ROLE WRITER");

        token = opened("R-STREAMING", writer);
        sql("REVOKE USAGE ON DATABASE SDB FROM ROLE WRITER");
        tell("USAGE on the database revoked", batch("R-STREAMING", token, writer, "{\"id\":6}"), all);
        sql("GRANT USAGE ON DATABASE SDB TO ROLE WRITER");

        token = opened("R-STREAMING", writer);
        tell("another role's batch on the channel", batch("R-STREAMING", token, "Bearer " + jwtFor("PUBLIC"),
            "{\"id\":7}"), all);
        tell("the owner's batch on the channel", batch("R-STREAMING", token, null, "{\"id\":8}"), all);

        token = opened("R-STREAMING", writer);
        sql("DROP ROLE WRITER");
        tell("the role dropped", batch("R-STREAMING", token, writer, "{\"id\":9}"), all);

        assertEquals(String.join("\n",
            "INSERT revoked, SELECT kept: 403 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED SQL access control error:"
                + " Insufficient privileges to operate on table 'R'. Your primary role WRITER must have INSERT granted"
                + " on TABLE SDB.PUBLIC.R. / channel SUCCESS inserted 1 errors 0 / [1]",
            "INSERT granted again, the same token: 200 / channel SUCCESS inserted 2 errors 0 / [1, 3]",
            "every privilege on the table revoked: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED Table"
                + " 'SDB.PUBLIC.R' does not exist or not authorized. / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED"
                + " inserted 2 errors 0 / [1, 3]",
            "USAGE on the schema revoked: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED Table 'SDB.PUBLIC.R' does"
                + " not exist or not authorized. / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED inserted 2 errors 0"
                + " / [1, 3]",
            "USAGE on the database revoked: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED Table 'SDB.PUBLIC.R'"
                + " does not exist or not authorized. / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED inserted 2"
                + " errors 0 / [1, 3]",
            "another role's batch on the channel: 404 ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED Table"
                + " 'SDB.PUBLIC.R' does not exist or not authorized. / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED"
                + " inserted 2 errors 0 / [1, 3]",
            "the owner's batch on the channel: 200 / channel ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED inserted 3"
                + " errors 0 / [1, 3, 8]",
            "the role dropped: 403 390189 Role 'WRITER' specified in the connect string does not exist or not"
                + " authorized. Contact your local system administrator, or attempt to login with another role, e.g."
                + " PUBLIC. / channel SUCCESS inserted 3 errors 0 / [1, 3, 8]"), String.join("\n", told));
    }
}
