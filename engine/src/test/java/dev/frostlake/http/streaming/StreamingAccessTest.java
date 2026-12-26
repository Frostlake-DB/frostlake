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

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Who a streaming request runs as. A server that asks for no sign-in lets every request in, under the role its
 * token asks for. One that asks for a password lets in a name and a password, and the scoped token they were
 * exchanged for.
 */
public class StreamingAccessTest extends StreamingEndpointTestBase {

    private static final String PASSWORD = "Right-Passw0rd-123";
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String GRANT = "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer";

    private boolean signIn;

    @Override
    protected EngineConfig config() {
        final EngineConfig config = super.config();
        if (signIn) {
            config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "password");
        }
        return config;
    }

    private void createObjects() {
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.OPEN_T (ID NUMBER)",
            "CREATE OR REPLACE TABLE SDB.PUBLIC.CLOSED_T (ID NUMBER)",
            "CREATE ROLE IF NOT EXISTS WRITER",
            "GRANT USAGE ON DATABASE SDB TO ROLE WRITER",
            "GRANT USAGE ON SCHEMA SDB.PUBLIC TO ROLE WRITER",
            "GRANT INSERT ON TABLE SDB.PUBLIC.OPEN_T TO ROLE WRITER",
            "GRANT ROLE WRITER TO ROLE SYSADMIN",
            "CREATE USER IF NOT EXISTS ALICE PASSWORD = '" + PASSWORD + "' DEFAULT_ROLE = WRITER",
            "GRANT ROLE WRITER TO USER ALICE");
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

    @Test
    public void aRequestRunsUnderTheRoleItsTokenAsksFor() throws Exception {
        createObjects();
        final String writer = "Bearer " + jwtFor("WRITER");
        final HttpResponse<String> opened = send("PUT", PIPES + "OPEN_T-STREAMING/channels/C", JSON, "{}",
            "Authorization", writer, "X-Snowflake-Authorization-Token-Type", "KEYPAIR_JWT");
        assertEquals(200, opened.statusCode(), opened.body());
        final HttpResponse<String> appended = send("POST", DATA + "OPEN_T-STREAMING/channels/C/rows?continuationToken="
            + json(opened).path("next_continuation_token").asString(), NDJSON, "{\"id\":1}\n",
            "Authorization", writer);
        assertEquals(200, appended.statusCode(), appended.body());
        assertEquals(Arrays.asList("1"), rows("SELECT ID FROM SDB.PUBLIC.OPEN_T"));

        // The role may not write the other table: the open is refused, and so is a batch sent under it.
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.CLOSED_T' does not exist or not authorized.",
            send("PUT", PIPES + "CLOSED_T-STREAMING/channels/C", JSON, "{}", "Authorization", writer));
        final String owners = open("CLOSED_T-STREAMING", "C");
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.CLOSED_T' does not exist or not authorized.",
            send("POST", DATA + "CLOSED_T-STREAMING/channels/C/rows?continuationToken=" + owners, NDJSON,
                "{\"id\":1}\n", "Authorization", writer));
        assertEquals(Arrays.asList("0"), rows("SELECT COUNT(*) FROM SDB.PUBLIC.CLOSED_T"));

        // A role that sees the table and may not write it is told so.
        sql("CREATE OR REPLACE TABLE SDB.PUBLIC.READ_T (ID NUMBER)",
            "GRANT SELECT ON TABLE SDB.PUBLIC.READ_T TO ROLE WRITER");
        assertRefused(403, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED", "SQL access control error:\nInsufficient"
            + " privileges to operate on table 'READ_T'. Your primary role WRITER must have INSERT granted on TABLE"
            + " SDB.PUBLIC.READ_T.",
            send("PUT", PIPES + "READ_T-STREAMING/channels/C", JSON, "{}", "Authorization", writer));

        // The role carries over into the scoped token, whether the JWT or the exchange's scope names it.
        final HttpResponse<String> exchanged = send("POST", "/oauth/token", FORM, GRANT + "&scope=localhost",
            "Authorization", writer);
        assertEquals(200, exchanged.statusCode(), exchanged.body());
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.CLOSED_T' does not exist or not authorized.",
            send("PUT", PIPES + "CLOSED_T-STREAMING/channels/D", JSON, "{}",
                "Authorization", "Bearer " + exchanged.body()));
        final HttpResponse<String> scoped = send("POST", "/oauth/token", FORM,
            GRANT + "&scope=localhost+session%3Arole%3AWRITER", "Authorization", "Bearer not.a.jwt");
        assertEquals(200, scoped.statusCode(), scoped.body());
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.CLOSED_T' does not exist or not authorized.",
            send("PUT", PIPES + "CLOSED_T-STREAMING/channels/E", JSON, "{}",
                "Authorization", "Bearer " + scoped.body()));
    }

    @Test
    public void aRoleTheUserMayNotTakeIsRefused() throws Exception {
        createObjects();
        final String sentence = "Role 'NO_SUCH_ROLE' specified in the connect string does not exist or not"
            + " authorized. Contact your local system administrator, or attempt to login with another role, e.g."
            + " PUBLIC.";
        assertRefused(403, "390189", sentence, send("POST", "/oauth/token", FORM, GRANT + "&scope=localhost",
            "Authorization", "Bearer " + jwtFor("NO_SUCH_ROLE")));
        assertRefused(403, "390189", sentence, send("PUT", PIPES + "OPEN_T-STREAMING/channels/C", JSON, "{}",
            "Authorization", "Bearer " + jwtFor("NO_SUCH_ROLE")));
    }

    @Test
    public void aServerThatAsksForAPasswordLetsInANameAndItsPassword() throws Exception {
        stopServer();
        signIn = true;
        startServer();
        createObjects();
        final String refusal = "Incorrect username or password was specified.";
        assertRefused(401, "390100", refusal, send("GET", "/v2/streaming/hostname", null, null));
        assertRefused(401, "390100", refusal, send("PUT", PIPES + "OPEN_T-STREAMING/channels/C", JSON, "{}"));
        assertRefused(401, "390100", refusal, send("PUT", PIPES + "OPEN_T-STREAMING/channels/C", JSON, "{}",
            "Authorization", basic("ALICE", "wrong")));
        // A key pair is not judged: a JWT opens nothing here.
        assertRefused(401, "390100", refusal, send("PUT", PIPES + "OPEN_T-STREAMING/channels/C", JSON, "{}",
            "Authorization", "Bearer " + jwtFor("WRITER")));
        assertRefused(401, "390100", refusal, send("POST", "/oauth/token", FORM, GRANT + "&scope=localhost",
            "Authorization", "Bearer " + jwtFor("WRITER")));
        assertRefused(401, "390100", refusal, send("POST", PIPES + "OPEN_T-STREAMING:bulk-channel-status", JSON,
            "{\"channel_names\":[\"C\"]}"));

        final String alice = basic("ALICE", PASSWORD);
        assertEquals("localhost", send("GET", "/v2/streaming/hostname", null, null, "Authorization", alice).body());
        final HttpResponse<String> opened = send("PUT", PIPES + "OPEN_T-STREAMING/channels/C", JSON, "{}",
            "Authorization", alice);
        assertEquals(200, opened.statusCode(), opened.body());
        // The scoped token exchanged for the name and the password stands for them.
        final HttpResponse<String> exchanged = send("POST", "/oauth/token", FORM, GRANT + "&scope=localhost",
            "Authorization", alice);
        assertEquals(200, exchanged.statusCode(), exchanged.body());
        final String scoped = "Bearer " + exchanged.body();
        final HttpResponse<String> appended = send("POST", DATA + "OPEN_T-STREAMING/channels/C/rows?continuationToken="
            + json(opened).path("next_continuation_token").asString(), NDJSON, "{\"id\":7}\n",
            "Authorization", scoped);
        assertEquals(200, appended.statusCode(), appended.body());
        assertEquals(Arrays.asList("7"), rows("SELECT ID FROM SDB.PUBLIC.OPEN_T"));
        final HttpResponse<String> status = send("POST", PIPES + "OPEN_T-STREAMING:bulk-channel-status", JSON,
            "{\"channel_names\":[\"C\"]}", "Authorization", scoped);
        assertEquals(1L, json(status).path("channel_statuses").path("C").path("rows_inserted").asLong());
        // The user's role may write one table and not the other.
        assertRefused(404, "ERR_TABLE_DOES_NOT_EXIST_NOT_AUTHORIZED",
            "Table 'SDB.PUBLIC.CLOSED_T' does not exist or not authorized.",
            send("PUT", PIPES + "CLOSED_T-STREAMING/channels/C", JSON, "{}", "Authorization", scoped));
    }
}
