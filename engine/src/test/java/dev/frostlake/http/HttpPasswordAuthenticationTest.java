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
package dev.frostlake.http;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A server started with {@code http.authentication=password} opens a session only for a user of the catalog who
 * gives their password, and runs it as that user in the user's default role: over {@code /api/execute} and
 * {@code /api/sessions} and the REST API by an {@code Authorization: Basic} header, over the endpoints Snowflake's
 * drivers use by the login's name and password. A login whose two stand for nobody is refused in the account's
 * words, with its code 390100.
 */
public class HttpPasswordAuthenticationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PASSWORD = "Right-Passw0rd-123";

    private final HttpClient client = HttpClient.newHttpClient();
    private DatabaseHttpServer server;
    private String baseUrl;
    private int port;

    @BeforeEach
    public void startServer() throws IOException {
        try (final ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "password");
        server = new DatabaseHttpServer(config);
        server.start();
        baseUrl = "http://localhost:" + port;
        // What an init script does before the server takes requests: it runs as the engine's own user.
        for (final String sql : new String[] {
            "CREATE DATABASE AUTH_DB",
            "CREATE TABLE AUTH_DB.PUBLIC.OPEN_T (A INT)",
            "CREATE TABLE AUTH_DB.PUBLIC.CLOSED_T (A INT)",
            "INSERT INTO AUTH_DB.PUBLIC.OPEN_T VALUES (7)",
            "CREATE ROLE ANALYST",
            "GRANT USAGE ON DATABASE AUTH_DB TO ROLE ANALYST",
            "GRANT USAGE ON SCHEMA AUTH_DB.PUBLIC TO ROLE ANALYST",
            "GRANT SELECT ON TABLE AUTH_DB.PUBLIC.OPEN_T TO ROLE ANALYST",
            "CREATE USER ALICE PASSWORD = '" + PASSWORD + "' DEFAULT_ROLE = ANALYST",
            "GRANT ROLE ANALYST TO USER ALICE",
            "CREATE USER BOB PASSWORD = '" + PASSWORD + "'",
            "CREATE USER CAROL PASSWORD = '" + PASSWORD + "' DEFAULT_ROLE = ANALYST",
            "CREATE USER DAVE",
            "CREATE USER ERIN PASSWORD = '" + PASSWORD + "' DISABLED = TRUE",
        }) {
            final ConcurrentDatabaseEngine engine = server.getEngine();
            final ExecutionResult result = engine.execute(sql, engine.getOrCreateSession("setup"));
            assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
        }
    }

    @AfterEach
    public void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    private HttpResponse<String> send(final String method, final String path, final String body,
                                      final String authorization) throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
            .header("Content-Type", "application/json").header("Accept", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> execute(final String sql, final String sessionId, final String authorization)
            throws Exception {
        return send("POST", "/api/execute", MAPPER.writeValueAsString(sessionId == null
            ? MAPPER.createObjectNode().put("sql", sql)
            : MAPPER.createObjectNode().put("sql", sql).put("sessionId", sessionId)), authorization);
    }

    private static String basic(final String user, final String password) {
        return BasicCredentials.header(user, password);
    }

    private static String cell(final HttpResponse<String> answer) {
        final JsonNode body = MAPPER.readTree(answer.body());
        assertTrue(body.get("success").asBoolean(), answer.body());
        return body.get("resultSets").get(0).get("rows").get(0).get(0).asString();
    }

    private void assertRefused(final HttpResponse<String> answer) {
        assertEquals(401, answer.statusCode(), answer.body());
        assertTrue(answer.headers().firstValue("WWW-Authenticate").orElse("").startsWith("Basic"));
        assertTrue(answer.body().contains("Incorrect username or password was specified."), answer.body());
    }

    @Test
    public void aRequestWithoutANameAndAPasswordThatHoldOpensNoSession() throws Exception {
        assertRefused(execute("SELECT 1", null, null));
        assertRefused(execute("SELECT 1", null, basic("ALICE", "wrong-password")));
        assertRefused(execute("SELECT 1", null, basic("NOBODY", PASSWORD)));
        assertRefused(execute("SELECT 1", null, basic("DAVE", "")));
        assertRefused(execute("SELECT 1", null, basic("DAVE", "anything")));
        assertRefused(execute("SELECT 1", null, basic("ERIN", PASSWORD)));
        assertRefused(execute("SELECT 1", null, "Basic not-base64!"));
        assertRefused(execute("SELECT 1", null, "Bearer " + PASSWORD));
        assertRefused(send("POST", "/api/sessions", "{}", null));
        assertRefused(send("GET", "/api/sessions", null, null));
        assertEquals(200, send("GET", "/api/health", null, null).statusCode(), "the health check asks for nothing");
    }

    @Test
    public void aSessionRunsAsTheUserWhoSignedInInTheirDefaultRole() throws Exception {
        final HttpResponse<String> first = execute("SELECT CURRENT_USER() || '/' || CURRENT_ROLE()", null,
            basic("alice", PASSWORD));
        assertEquals(200, first.statusCode(), first.body());
        assertEquals("ALICE/ANALYST", cell(first));
        final JsonNode body = MAPPER.readTree(first.body());
        final String session = body.get("sessionId").asString();
        assertEquals("ALICE", body.get("namespace").get("user").asString());
        // The session's id resumes it without the password.
        assertEquals("ALICE/ANALYST", cell(execute("SELECT CURRENT_USER() || '/' || CURRENT_ROLE()", session, null)));
        // No default role, and a default role the user was never granted: PUBLIC.
        assertEquals("BOB/PUBLIC", cell(execute("SELECT CURRENT_USER() || '/' || CURRENT_ROLE()", null,
            basic("BOB", PASSWORD))));
        assertEquals("CAROL/PUBLIC", cell(execute("SELECT CURRENT_USER() || '/' || CURRENT_ROLE()", null,
            basic("CAROL", PASSWORD))));
        final HttpResponse<String> created = send("POST", "/api/sessions", "{}", basic("ALICE", PASSWORD));
        assertEquals(200, created.statusCode(), created.body());
        assertEquals("ALICE", MAPPER.readTree(created.body()).get("namespace").get("user").asString());
        assertEquals(200, send("GET", "/api/sessions", null, basic("ALICE", PASSWORD)).statusCode());
    }

    @Test
    public void theUsersRolesDecideWhatTheSessionReaches() throws Exception {
        final String alice = basic("ALICE", PASSWORD);
        assertEquals("7", cell(execute("SELECT A FROM AUTH_DB.PUBLIC.OPEN_T", null, alice)));
        final JsonNode closed = MAPPER.readTree(execute("SELECT A FROM AUTH_DB.PUBLIC.CLOSED_T", null, alice).body());
        assertFalse(closed.get("success").asBoolean(), closed.toString());
        final JsonNode bob = MAPPER.readTree(execute("SELECT A FROM AUTH_DB.PUBLIC.OPEN_T", null,
            basic("BOB", PASSWORD)).body());
        assertFalse(bob.get("success").asBoolean(), bob.toString());
        final JsonNode role = MAPPER.readTree(execute("USE ROLE ANALYST", null, basic("BOB", PASSWORD)).body());
        assertFalse(role.get("success").asBoolean(), "a role the user was not granted: " + role);
    }

    @Test
    public void aSessionNobodySignedInToIsNotResumed() throws Exception {
        final HttpResponse<String> answer = execute("SELECT CURRENT_USER()", "setup", null);
        assertNotEquals(200, answer.statusCode(), answer.body());
        // Nor with a user's name and password: a session takes the id the server gives it.
        assertEquals(404, execute("SELECT CURRENT_USER()", "setup", basic("ALICE", PASSWORD)).statusCode());
    }

    @Test
    public void theRestApiOpensItsSessionForTheUser() throws Exception {
        final HttpResponse<String> refused = send("GET", "/api/v2/databases", null, null);
        assertEquals(401, refused.statusCode(), refused.body());
        assertEquals("390100", MAPPER.readTree(refused.body()).get("code").asString());
        assertEquals(401, send("GET", "/api/v2/databases", null, basic("ALICE", "wrong")).statusCode());
        final HttpResponse<String> listed = send("GET", "/api/v2/databases", null, basic("ALICE", PASSWORD));
        assertEquals(200, listed.statusCode(), listed.body());
        assertTrue(listed.body().contains("AUTH_DB"), listed.body());
    }

    @Test
    public void aSnowflakeDriversLoginGivesItsNameAndPassword() throws Exception {
        final String login = "/session/v1/login-request?requestId=1";
        for (final String data : new String[] {
            "{\"LOGIN_NAME\":\"ALICE\",\"PASSWORD\":\"wrong-password\"}",
            "{\"LOGIN_NAME\":\"NOBODY\",\"PASSWORD\":\"" + PASSWORD + "\"}",
            "{\"LOGIN_NAME\":\"ALICE\"}",
            "{\"PASSWORD\":\"" + PASSWORD + "\"}",
        }) {
            final JsonNode refused = MAPPER.readTree(send("POST", login, "{\"data\":" + data + "}", null).body());
            assertFalse(refused.get("success").asBoolean(), refused.toString());
            assertEquals("390100", refused.get("code").asString());
            assertEquals("Incorrect username or password was specified.", refused.get("message").asString());
        }
        final JsonNode opened = MAPPER.readTree(send("POST", login,
            "{\"data\":{\"LOGIN_NAME\":\"alice\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null).body());
        assertTrue(opened.get("success").asBoolean(), opened.toString());
        assertEquals("ALICE", opened.get("data").get("displayUserName").asString());
        assertEquals("ANALYST", opened.get("data").get("sessionInfo").get("roleName").asString());
        final String token = opened.get("data").get("token").asString();
        final JsonNode ran = MAPPER.readTree(send("POST", "/queries/v1/query-request?requestId=2",
            "{\"sqlText\":\"SELECT CURRENT_USER()\",\"sequenceId\":1}", "Snowflake Token=\"" + token + "\"").body());
        assertTrue(ran.get("success").asBoolean(), ran.toString());
        assertEquals("ANALYST", ran.get("data").get("finalRoleName").asString());
        // The token of a session nobody signed in to is no session's.
        final JsonNode setup = MAPPER.readTree(send("POST", "/queries/v1/query-request?requestId=3",
            "{\"sqlText\":\"SELECT 1\",\"sequenceId\":1}", "Snowflake Token=\"setup\"").body());
        assertFalse(setup.get("success").asBoolean(), setup.toString());
    }

    @Test
    public void theJdbcDriverSignsInWithItsUserAndPassword() throws Exception {
        final String url = "jdbc:frostlake://localhost:" + port + "/AUTH_DB";
        try (Connection connection = DriverManager.getConnection(url, "ALICE", PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT CURRENT_USER(), CURRENT_ROLE(), A FROM PUBLIC.OPEN_T")) {
            assertTrue(rows.next());
            assertEquals("ALICE", rows.getString(1));
            assertEquals("ANALYST", rows.getString(2));
            assertEquals(7, rows.getInt(3));
        }
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                DriverManager.getConnection(url, "ALICE", "wrong-password").close();
            }
        });
        assertEquals("Failed to create connection: Incorrect username or password was specified.",
            refused.getMessage());
        assertEquals(390100, refused.getErrorCode());
        assertEquals("08001", refused.getSQLState());
    }

    @Test
    public void theSettingIsNoneOrPassword() {
        final EngineConfig config = new EngineConfig();
        assertFalse(config.isHttpPasswordAuthentication(), "nothing is asked unless the setting says so");
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "NONE");
        assertFalse(config.isHttpPasswordAuthentication());
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "Password");
        assertTrue(config.isHttpPasswordAuthentication());
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "passwrd");
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                config.isHttpPasswordAuthentication();
            }
        });
    }

    @Test
    public void aSessionStartsWhereItsUsersDefaultsSay() throws Exception {
        final ConcurrentDatabaseEngine engine = server.getEngine();
        for (final String sql : new String[] {
            "CREATE WAREHOUSE AUTH_WH",
            "GRANT USAGE ON WAREHOUSE AUTH_WH TO ROLE ANALYST",
            "ALTER USER ALICE SET DEFAULT_WAREHOUSE = AUTH_WH DEFAULT_NAMESPACE = AUTH_DB",
            "ALTER USER CAROL SET DEFAULT_WAREHOUSE = NO_SUCH_WH DEFAULT_NAMESPACE = 'NO_SUCH_DB.S'",
            "ALTER USER BOB SET DEFAULT_WAREHOUSE = AUTH_WH DEFAULT_NAMESPACE = 'AUTH_DB.PUBLIC'",
            "CREATE USER FRANK PASSWORD = '" + PASSWORD + "' DEFAULT_WAREHOUSE = AUTH_WH"
                + " DEFAULT_NAMESPACE = 'AUTH_DB.PUBLIC'",
            "GRANT ROLE ANALYST TO USER FRANK",
            "CREATE USER GRACE PASSWORD = '" + PASSWORD + "' DEFAULT_WAREHOUSE = AUTH_WH"
                + " DEFAULT_NAMESPACE = 'AUTH_DB.PUBLIC' DEFAULT_SECONDARY_ROLES = ()",
            "GRANT ROLE ANALYST TO USER GRACE",
        }) {
            assertTrue(engine.execute(sql, engine.getOrCreateSession("setup")).isSuccess(), sql);
        }
        final JsonNode opened = MAPPER.readTree(send("POST", "/session/v1/login-request?requestId=1",
            "{\"data\":{\"LOGIN_NAME\":\"ALICE\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null).body());
        assertTrue(opened.get("success").asBoolean(), opened.toString());
        final JsonNode info = opened.get("data").get("sessionInfo");
        assertEquals("AUTH_WH", info.get("warehouseName").asString());
        assertEquals("AUTH_DB", info.get("databaseName").asString());
        // A namespace naming a database alone enters no schema, though the role may use PUBLIC (live-verified).
        assertTrue(info.path("schemaName").isNull() || info.path("schemaName").isMissingNode(), info.toString());

        final HttpResponse<String> ran = send("POST", "/api/execute",
            "{\"sql\":\"SELECT CURRENT_WAREHOUSE() || '/' || CURRENT_DATABASE() || '/' || NVL(CURRENT_SCHEMA(), '-')\"}",
            basic("ALICE", PASSWORD));
        assertEquals(200, ran.statusCode(), ran.body());
        assertTrue(ran.body().contains("AUTH_WH/AUTH_DB/-"), ran.body());

        // Defaults the session's role may not use leave it in no warehouse and no database (live-verified).
        final JsonNode unprivileged = MAPPER.readTree(send("POST", "/session/v1/login-request?requestId=3",
            "{\"data\":{\"LOGIN_NAME\":\"BOB\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null).body());
        assertTrue(unprivileged.get("success").asBoolean(), unprivileged.toString());
        assertEquals("PUBLIC", unprivileged.get("data").get("sessionInfo").get("roleName").asString());
        assertTrue(unprivileged.get("data").get("sessionInfo").path("warehouseName").isNull()
            || unprivileged.get("data").get("sessionInfo").path("warehouseName").isMissingNode(),
            unprivileged.toString());
        assertTrue(unprivileged.get("data").get("sessionInfo").path("databaseName").isNull()
            || unprivileged.get("data").get("sessionInfo").path("databaseName").isMissingNode(),
            unprivileged.toString());

        // A role the user holds but did not make their default is in use as a secondary role, and reaches the
        // defaults as the primary role would; with no secondary roles it reaches nothing (live-verified).
        final JsonNode secondary = MAPPER.readTree(send("POST", "/session/v1/login-request?requestId=4",
            "{\"data\":{\"LOGIN_NAME\":\"FRANK\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null).body())
            .get("data").get("sessionInfo");
        assertEquals("PUBLIC", secondary.get("roleName").asString());
        assertEquals("AUTH_WH", secondary.get("warehouseName").asString());
        assertEquals("AUTH_DB", secondary.get("databaseName").asString());
        assertEquals("PUBLIC", secondary.get("schemaName").asString());
        final JsonNode alone = MAPPER.readTree(send("POST", "/session/v1/login-request?requestId=5",
            "{\"data\":{\"LOGIN_NAME\":\"GRACE\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null).body())
            .get("data").get("sessionInfo");
        assertEquals("PUBLIC", alone.get("roleName").asString());
        assertTrue(alone.path("warehouseName").isNull() || alone.path("warehouseName").isMissingNode(),
            alone.toString());
        assertTrue(alone.path("databaseName").isNull() || alone.path("databaseName").isMissingNode(),
            alone.toString());

        // Defaults that name nothing leave the session where a session starts.
        final JsonNode nowhere = MAPPER.readTree(send("POST", "/session/v1/login-request?requestId=2",
            "{\"data\":{\"LOGIN_NAME\":\"CAROL\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null).body());
        assertTrue(nowhere.get("success").asBoolean(), nowhere.toString());
        assertTrue(nowhere.get("data").get("sessionInfo").path("databaseName").isNull()
            || nowhere.get("data").get("sessionInfo").path("databaseName").isMissingNode(), nowhere.toString());
    }

    @Test
    public void aDisabledUsersLoginIsRefusedAsDisabledWhateverItsPassword() throws Exception {
        for (final String password : new String[] {PASSWORD, "wrong-password"}) {
            final JsonNode refused = MAPPER.readTree(send("POST", "/session/v1/login-request?requestId=1",
                "{\"data\":{\"LOGIN_NAME\":\"erin\",\"PASSWORD\":\"" + password + "\"}}", null).body());
            assertFalse(refused.get("success").asBoolean(), refused.toString());
            assertEquals("390101", refused.get("code").asString());
            assertEquals("User access disabled. Contact your local system administrator.",
                refused.get("message").asString());
        }
    }

    private void setUp(final String... statements) {
        final ConcurrentDatabaseEngine engine = server.getEngine();
        for (final String sql : statements) {
            final ExecutionResult result = engine.execute(sql, engine.getOrCreateSession("setup"));
            assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
        }
    }

    private JsonNode login(final String user) throws Exception {
        final JsonNode opened = MAPPER.readTree(send("POST", "/session/v1/login-request?requestId=1",
            "{\"data\":{\"LOGIN_NAME\":\"" + user + "\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null).body());
        assertTrue(opened.get("success").asBoolean(), opened.toString());
        return opened.get("data");
    }

    private JsonNode driverQuery(final String token, final String sql) throws Exception {
        return MAPPER.readTree(send("POST", "/queries/v1/query-request?requestId=2",
            "{\"sqlText\":\"" + sql + "\",\"sequenceId\":1}", "Snowflake Token=\"" + token + "\"").body());
    }

    @Test
    public void aDefaultSchemaTheRoleMayNotUseLeavesTheSessionInItsDatabase() throws Exception {
        setUp("CREATE SCHEMA AUTH_DB.CLOSED_S", "ALTER USER ALICE SET DEFAULT_NAMESPACE = 'AUTH_DB.CLOSED_S'");
        final JsonNode closed = login("ALICE").get("sessionInfo");
        assertEquals("AUTH_DB", closed.get("databaseName").asString());
        assertTrue(closed.path("schemaName").isNull() || closed.path("schemaName").isMissingNode(), closed.toString());
        setUp("GRANT USAGE ON SCHEMA AUTH_DB.CLOSED_S TO ROLE ANALYST");
        assertEquals("CLOSED_S", login("ALICE").get("sessionInfo").get("schemaName").asString());
    }

    @Test
    public void theRestApiAsksForThePasswordThatHoldsNow() throws Exception {
        final String path = "/api/v2/databases";
        final String asked = basic("ALICE", PASSWORD);
        final String[][] changes = {
            {"ALTER USER ALICE SET DISABLED = TRUE", "ALTER USER ALICE SET DISABLED = FALSE"},
            {"ALTER USER ALICE SET LOGIN_NAME = 'ALICIA'", "ALTER USER ALICE SET LOGIN_NAME = 'ALICE'"},
            {"DROP USER ALICE", "CREATE USER ALICE PASSWORD = '" + PASSWORD + "'"},
            {"ALTER USER ALICE SET PASSWORD = 'Other-Passw0rd-456'", "SELECT 1"},
        };
        for (final String[] change : changes) {
            assertEquals(200, send("GET", path, null, asked).statusCode(), change[0]);
            setUp(change[0]);
            final HttpResponse<String> refused = send("GET", path, null, asked);
            assertEquals(401, refused.statusCode(), change[0] + " -> " + refused.body());
            assertTrue(refused.body().contains("Incorrect username or password was specified."), refused.body());
            setUp(change[1]);
        }
        // The user of the same name created since holds none of the roles the dropped one signed in with.
        final HttpResponse<String> listed = send("GET", path, null, basic("ALICE", "Other-Passw0rd-456"));
        assertEquals(200, listed.statusCode(), listed.body());
        assertFalse(listed.body().contains("AUTH_DB"), listed.body());
    }

    @Test
    public void theRestApiOpensANewSessionForAUserCreatedAnew() throws Exception {
        final String asked = basic("ALICE", PASSWORD);
        assertTrue(send("GET", "/api/v2/databases", null, asked).body().contains("AUTH_DB"));
        setUp("CREATE OR REPLACE USER ALICE PASSWORD = '" + PASSWORD + "'");
        final HttpResponse<String> listed = send("GET", "/api/v2/databases", null, asked);
        assertEquals(200, listed.statusCode(), listed.body());
        assertFalse(listed.body().contains("AUTH_DB"), listed.body());
    }

    @Test
    public void aSessionServesItsUserWhileTheUserIsThereAndEnabled() throws Exception {
        for (final String end : new String[] {"ALTER USER ALICE SET DISABLED = TRUE", "DROP USER BOB"}) {
            final String user = end.contains("BOB") ? "BOB" : "ALICE";
            final String session = MAPPER.readTree(send("POST", "/api/sessions", "", basic(user, PASSWORD)).body())
                .get("sessionId").asString();
            final String token = login(user).get("token").asString();
            // A new password asks a session that is open for nothing.
            setUp("ALTER USER " + user + " SET PASSWORD = 'Other-Passw0rd-456'");
            assertEquals(user, cell(execute("SELECT CURRENT_USER()", session, null)));
            assertTrue(driverQuery(token, "SELECT 1").get("success").asBoolean());
            setUp(end);
            assertEquals(404, execute("SELECT CURRENT_USER()", session, null).statusCode(), end);
            assertEquals("390112", driverQuery(token, "SELECT 1").get("code").asString(), end);
        }
    }

    @Test
    public void aDriversLogoutEndsItsSessionAndRollsItsTransactionBack() throws Exception {
        setUp("GRANT INSERT ON TABLE AUTH_DB.PUBLIC.OPEN_T TO ROLE ANALYST");
        final String token = login("ALICE").get("token").asString();
        assertTrue(driverQuery(token, "BEGIN").get("success").asBoolean());
        assertTrue(driverQuery(token, "INSERT INTO AUTH_DB.PUBLIC.OPEN_T VALUES (8)").get("success").asBoolean());
        final JsonNode out = MAPPER.readTree(send("POST", "/session?delete=true&requestId=3", "{}",
            "Snowflake Token=\"" + token + "\"").body());
        assertTrue(out.get("success").asBoolean(), out.toString());
        final JsonNode after = driverQuery(token, "SELECT 41+1");
        assertFalse(after.get("success").asBoolean(), after.toString());
        assertEquals("390112", after.get("code").asString());
        final ConcurrentDatabaseEngine engine = server.getEngine();
        final SessionContext setup = engine.getOrCreateSession("setup");
        assertEquals(0, engine.executeQuery("SHOW TRANSACTIONS IN ACCOUNT", setup).getRowCount());
        assertEquals("1", String.valueOf(engine.executeQuery("SELECT COUNT(*) FROM AUTH_DB.PUBLIC.OPEN_T", setup)
            .getRows().get(0).getValue(0)));
    }
}
