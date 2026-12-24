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

import dev.frostlake.LiveSnowflake;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.types.NumericType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Over a real socket: a statement that runs the heap out is answered as a statement that failed - to a client of
 * {@code /api/execute} and to Snowflake's driver alike - and the server serves on. The session keeps its transaction
 * and runs its next statement, another session writes the table the failed statement was changing, and the health
 * check answers. The heap is not filled: a function throws the Error an allocation that failed would throw. Engine
 * only: the server under test is the local one.
 */
public class OutOfMemoryStatementWireTest {

    private static final String REFUSAL = "SQL execution error: the statement ran out of memory. Set "
        + "query.memory.limitMb to refuse such a statement before the heap is full.";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static DatabaseHttpServer server;
    private static String baseUrl;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeAll
    public static void startServer() throws IOException {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        server = new DatabaseHttpServer(config);
        server.getEngine().getEngine().getFunctionRegistry().register(
            new BuiltInFunction("EXHAUST", NumericType.INTEGER) {
                @Override
                public Object evaluate(final List<Object> args) {
                    if (((Number) args.get(0)).intValue() == 2) {
                        throw new OutOfMemoryError("Java heap space");
                    }
                    return args.get(0);
                }

                @Override
                public int getMinArgCount() {
                    return 1;
                }

                @Override
                public int getMaxArgCount() {
                    return 1;
                }
            });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getPort();
    }

    @AfterAll
    public static void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    /** One request's parsed answer, which is a 200 whether its statement succeeded or failed. */
    private JsonNode send(final String sql, final String sessionId) throws Exception {
        final Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("sql", sql);
        body.put("sessionId", sessionId);
        body.put("requireSession", Boolean.FALSE);
        final HttpResponse<String> response = client.send(HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/api/execute"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), sql + " -> " + response.body());
        return MAPPER.readTree(response.body());
    }

    /** A statement that must succeed, answering its first cell as text. */
    private String cell(final String sql, final String sessionId) throws Exception {
        final JsonNode json = send(sql, sessionId);
        assertTrue(json.get("success").asBoolean(), sql + " -> " + json);
        final JsonNode rows = json.get("resultSets").get(0).get("rows");
        return rows.isEmpty() ? null : rows.get(0).get(0).asString();
    }

    private int health() throws Exception {
        return client.send(HttpRequest.newBuilder().uri(URI.create(baseUrl + "/api/health")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    public void theStatementFailsAndItsSessionAndTheOthersGoOn() throws Exception {
        cell("CREATE OR REPLACE DATABASE oom_http", "oom-a");
        cell("CREATE TABLE oom_http.public.t (k INT)", "oom-a");
        cell("INSERT INTO oom_http.public.t VALUES (1), (2), (3)", "oom-a");
        cell("BEGIN", "oom-a");
        cell("INSERT INTO oom_http.public.t VALUES (4)", "oom-a");

        final JsonNode failed = send("UPDATE oom_http.public.t SET k = EXHAUST(k) + 100", "oom-a");
        assertFalse(failed.get("success").asBoolean(), failed.toString());
        assertEquals(REFUSAL, failed.get("errorMessage").asString());
        assertEquals("oom-a", failed.get("sessionId").asString());

        // The session is in its transaction still, the work before the failed statement in it and nothing of the
        // statement itself.
        assertEquals("1,2,3,4", cell("SELECT LISTAGG(k, ',') WITHIN GROUP (ORDER BY k) FROM oom_http.public.t",
            "oom-a"));
        assertEquals("true", cell("SELECT CURRENT_TRANSACTION() IS NOT NULL", "oom-a"));
        cell("COMMIT", "oom-a");
        // The failed statement holds no lock: another session writes the table at once.
        cell("ALTER SESSION SET LOCK_TIMEOUT = 1", "oom-b");
        cell("UPDATE oom_http.public.t SET k = k + 10", "oom-b");
        assertEquals("11,12,13,14", cell("SELECT LISTAGG(k, ',') WITHIN GROUP (ORDER BY k) FROM oom_http.public.t",
            "oom-b"));
        assertEquals(200, health());
    }

    @Test
    public void snowflakesDriverReadsTheFailureAndRunsItsNextStatement() throws Exception {
        final Properties properties = new Properties();
        properties.put("user", "any_user");
        properties.put("password", "any_password");
        properties.put("disablePlatformDetection", "true");
        try (Connection connection = DriverManager.getConnection("jdbc:snowflake://127.0.0.1:" + server.getPort()
                + "/?account=frostlake&ssl=off", properties);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE OR REPLACE DATABASE oom_sf");
            statement.execute("CREATE TABLE oom_sf.public.t (k INT)");
            assertEquals(3, statement.executeUpdate("INSERT INTO oom_sf.public.t VALUES (1), (2), (3)"));
            assertEquals(REFUSAL, assertThrows(SQLException.class, new Executable() {
                @Override
                public void execute() throws SQLException {
                    statement.executeUpdate("UPDATE oom_sf.public.t SET k = EXHAUST(k) + 100");
                }
            }).getMessage());
            assertEquals(REFUSAL, assertThrows(SQLException.class, new Executable() {
                @Override
                public void execute() throws SQLException {
                    statement.executeQuery("SELECT EXHAUST(k) FROM oom_sf.public.t ORDER BY k");
                }
            }).getMessage());
            try (ResultSet rs = statement.executeQuery(
                    "SELECT LISTAGG(k, ',') WITHIN GROUP (ORDER BY k) FROM oom_sf.public.t")) {
                assertTrue(rs.next());
                assertEquals("1,2,3", rs.getString(1));
            }
        }
        assertEquals(200, health());
    }
}
