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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.LiveSnowflake;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.QueryHistory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The session parameters a login carries are set by each parameter's own kind, whatever JSON type the driver wrote
 * the value in: Snowflake's JDBC driver sends a connection property given as text - a URL's or a properties file's
 * {@code USE_CACHED_RESULT=false} - as text, and one given as a Boolean or an Integer as that. A parameter the session
 * does not have and a value its kind cannot read are left out, the login succeeding without them, and no statement
 * fails on their account. Engine only: the endpoint under test is local.
 */
public class SnowflakeLoginParametersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SERVER = "http://frostlake.local";

    private static DatabaseHttpServer server;
    private static String url;

    @BeforeAll
    public static void startServer() throws IOException {
        assumeFalse(LiveSnowflake.enabled(), "the endpoint under test is local");
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        server = new DatabaseHttpServer(config);
        server.start();
        url = "jdbc:snowflake://127.0.0.1:" + server.getPort() + "/?account=frostlake&ssl=off";
    }

    @AfterAll
    public static void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    private static Properties login() {
        final Properties properties = new Properties();
        properties.put("user", "any_user");
        properties.put("password", "any_password");
        properties.put("disablePlatformDetection", "true");
        return properties;
    }

    /** The row SHOW PARAMETERS lists for one parameter: its name, value, default, level and type. */
    private static String shown(final Statement statement, final String name) throws SQLException {
        final List<String> rows = new ArrayList<String>();
        try (ResultSet rs = statement.executeQuery("SHOW PARAMETERS LIKE '" + name + "'")) {
            while (rs.next()) {
                rows.add(rs.getString("key") + "|" + rs.getString("value") + "|" + rs.getString("default") + "|"
                    + rs.getString("level") + "|" + rs.getString("type"));
            }
        }
        assertEquals(1, rows.size(), rows.toString());
        return rows.get(0);
    }

    @Test
    public void theDriverSetsABooleanANumberAndATextGivenAsText() throws SQLException {
        final Properties properties = login();
        properties.put("USE_CACHED_RESULT", "false");
        properties.put("WEEK_START", "3");
        properties.put("QUERY_TAG", "nightly load");
        try (Connection connection = DriverManager.getConnection(url, properties);
             Statement statement = connection.createStatement()) {
            assertEquals("USE_CACHED_RESULT|false|true|SESSION|BOOLEAN", shown(statement, "USE_CACHED_RESULT"));
            assertEquals("WEEK_START|3|0|SESSION|NUMBER", shown(statement, "WEEK_START"));
            assertEquals("QUERY_TAG|nightly load||SESSION|STRING", shown(statement, "QUERY_TAG"));
        }
    }

    @Test
    public void theDriverSetsAParameterGivenInTheConnectionUrl() throws SQLException {
        try (Connection connection = DriverManager.getConnection(url + "&USE_CACHED_RESULT=FALSE&WEEK_START=5",
                login());
             Statement statement = connection.createStatement()) {
            assertEquals("USE_CACHED_RESULT|false|true|SESSION|BOOLEAN", shown(statement, "USE_CACHED_RESULT"));
            assertEquals("WEEK_START|5|0|SESSION|NUMBER", shown(statement, "WEEK_START"));
        }
    }

    @Test
    public void theDriverSetsABooleanANumberAndATextGivenAsTheirOwnType() throws SQLException {
        final Properties properties = login();
        properties.put("USE_CACHED_RESULT", Boolean.FALSE);
        properties.put("WEEK_START", Integer.valueOf(3));
        properties.put("QUERY_TAG", "nightly load");
        try (Connection connection = DriverManager.getConnection(url, properties);
             Statement statement = connection.createStatement()) {
            assertEquals("USE_CACHED_RESULT|false|true|SESSION|BOOLEAN", shown(statement, "USE_CACHED_RESULT"));
            assertEquals("WEEK_START|3|0|SESSION|NUMBER", shown(statement, "WEEK_START"));
            assertEquals("QUERY_TAG|nightly load||SESSION|STRING", shown(statement, "QUERY_TAG"));
        }
    }

    @Test
    public void theDriverSetsATextParameterGivenAsANumberOrABoolean() throws SQLException {
        final Properties properties = login();
        properties.put("QUERY_TAG", Integer.valueOf(42));
        properties.put("TRACE_LEVEL", Boolean.TRUE);
        try (Connection connection = DriverManager.getConnection(url, properties);
             Statement statement = connection.createStatement()) {
            assertEquals("QUERY_TAG|42||SESSION|STRING", shown(statement, "QUERY_TAG"));
            // No level of tracing is called true: the parameter keeps its default, and the login stands.
            assertEquals("TRACE_LEVEL|OFF|OFF||STRING", shown(statement, "TRACE_LEVEL"));
        }
    }

    /** A login over a socketless endpoint with the session parameters given, answering the session's token. */
    private static String rawLogin(final SnowflakeDirectEndpoint endpoint, final ObjectNode sessionParameters) {
        return loginAnswer(endpoint, sessionParameters).path("token").asString();
    }

    /** What a login with the session parameters given is answered: its token, and the parameters the driver reads. */
    private static JsonNode loginAnswer(final SnowflakeDirectEndpoint endpoint, final ObjectNode sessionParameters) {
        final ObjectNode body = MAPPER.createObjectNode();
        final ObjectNode data = body.putObject("data");
        data.put("LOGIN_NAME", "frostlake");
        data.put("PASSWORD", "frostlake");
        data.set("SESSION_PARAMETERS", sessionParameters);
        final JsonNode answer = post(endpoint, "/session/v1/login-request", null, body);
        assertTrue(answer.path("success").asBoolean(), answer.toString());
        return answer.path("data");
    }

    /** A parameter of a login's answer as the driver reads it, its JSON text; null where the answer names none. */
    private static String answered(final JsonNode login, final String name) {
        for (final JsonNode parameter : login.path("parameters")) {
            if (name.equals(parameter.path("name").asString())) {
                return parameter.path("value").toString();
            }
        }
        return null;
    }

    private static JsonNode post(final SnowflakeDirectEndpoint endpoint, final String path, final String token,
                                 final ObjectNode body) {
        final Map<String, List<String>> headers = new HashMap<String, List<String>>();
        headers.put("Content-Type", Collections.singletonList("application/json"));
        if (token != null) {
            headers.put("authorization", Collections.singletonList("Snowflake Token=\"" + token + "\""));
        }
        final SnowflakeDirectResponse response = endpoint.answer(URI.create(SERVER + path), headers,
            MAPPER.writeValueAsBytes(body));
        assertEquals(200, response.getStatus());
        return MAPPER.readTree(response.getBody());
    }

    /** A statement's rows over the socketless endpoint, each row's cells joined by {@code |}. */
    private static List<String> rawRows(final SnowflakeDirectEndpoint endpoint, final String token, final String sql) {
        final ObjectNode body = MAPPER.createObjectNode();
        body.put("sqlText", sql);
        body.put("sequenceId", 1);
        final JsonNode answer = post(endpoint, "/queries/v1/query-request?requestId=" + UUID.randomUUID(),
            token, body);
        assertTrue(answer.path("success").asBoolean(), answer.toString());
        final List<String> rows = new ArrayList<String>();
        for (final JsonNode row : answer.path("data").path("rowset")) {
            final StringBuilder cells = new StringBuilder();
            for (final JsonNode cell : row) {
                cells.append(cells.length() > 0 ? "|" : "").append(cell.isNull() ? "null" : cell.asString());
            }
            rows.add(cells.toString());
        }
        return rows;
    }

    /** The row SHOW PARAMETERS lists for one parameter over the socketless endpoint, its description left out. */
    private static String rawShown(final SnowflakeDirectEndpoint endpoint, final String token, final String name) {
        final List<String> rows = rawRows(endpoint, token, "SHOW PARAMETERS LIKE '" + name + "'");
        assertEquals(1, rows.size(), rows.toString());
        final String[] cells = rows.get(0).split("\\|", -1);
        return cells[0] + "|" + cells[1] + "|" + cells[2] + "|" + cells[3] + "|" + cells[cells.length - 1];
    }

    /** A login's parameters: the result format the test reads rows in, and the ones a test adds. */
    private static ObjectNode parameters() {
        final ObjectNode parameters = MAPPER.createObjectNode();
        parameters.put("JDBC_QUERY_RESULT_FORMAT", "JSON");
        return parameters;
    }

    @Test
    public void aLoginSetsEachParameterByItsKindWhateverJsonTypeCarriesIt() {
        final DatabaseEngine engine = new DatabaseEngine();
        try (SnowflakeDirectEndpoint endpoint = SnowflakeDirectEndpoint.of(engine)) {
            final ObjectNode asText = parameters();
            asText.put("USE_CACHED_RESULT", " False ");
            asText.put("WEEK_START", "3");
            asText.put("LOCK_TIMEOUT", "-0");
            asText.put("QUERY_TAG", "it's a\\b");
            asText.put("timezone", "Europe/Warsaw");
            asText.put("AUTOCOMMIT", "false");
            asText.put("MULTI_STATEMENT_COUNT", "0");
            final JsonNode textLogin = loginAnswer(endpoint, asText);
            String token = textLogin.path("token").asString();
            // The login's answer tells the driver what the session now holds, each value in its own JSON type.
            assertEquals("false", answered(textLogin, "AUTOCOMMIT"));
            assertEquals("false", answered(textLogin, "USE_CACHED_RESULT"));
            assertEquals("3", answered(textLogin, "WEEK_START"));
            assertEquals("\"Europe/Warsaw\"", answered(textLogin, "TIMEZONE"));
            // A text of several statements runs in a session whose login set the count to any number.
            assertEquals(List.of("Multiple statements executed successfully."),
                rawRows(endpoint, token, "SELECT 1; SELECT 2"));
            assertEquals("USE_CACHED_RESULT|false|true|SESSION|BOOLEAN",
                rawShown(endpoint, token, "USE_CACHED_RESULT"));
            assertEquals("WEEK_START|3|0|SESSION|NUMBER", rawShown(endpoint, token, "WEEK_START"));
            assertEquals("LOCK_TIMEOUT|0|43200|SESSION|NUMBER", rawShown(endpoint, token, "LOCK_TIMEOUT"));
            assertEquals("QUERY_TAG|it's a\\b||SESSION|STRING", rawShown(endpoint, token, "QUERY_TAG"));
            assertEquals("TIMEZONE|Europe/Warsaw|America/Los_Angeles|SESSION|STRING",
                rawShown(endpoint, token, "TIMEZONE"));

            final ObjectNode asItself = parameters();
            asItself.put("USE_CACHED_RESULT", false);
            asItself.put("ABORT_DETACHED_QUERY", true);
            asItself.put("WEEK_START", 3);
            asItself.put("QUERY_TAG", "nightly load");
            asItself.put("AUTOCOMMIT", false);
            asItself.put("MULTI_STATEMENT_COUNT", 0);
            final JsonNode typedLogin = loginAnswer(endpoint, asItself);
            token = typedLogin.path("token").asString();
            assertEquals("USE_CACHED_RESULT|false|true|SESSION|BOOLEAN",
                rawShown(endpoint, token, "USE_CACHED_RESULT"));
            assertEquals("ABORT_DETACHED_QUERY|true|false|SESSION|BOOLEAN",
                rawShown(endpoint, token, "ABORT_DETACHED_QUERY"));
            assertEquals("WEEK_START|3|0|SESSION|NUMBER", rawShown(endpoint, token, "WEEK_START"));
            assertEquals("QUERY_TAG|nightly load||SESSION|STRING", rawShown(endpoint, token, "QUERY_TAG"));
            assertEquals(List.of("Multiple statements executed successfully."),
                rawRows(endpoint, token, "SELECT 1; SELECT 2"));
            assertEquals("false", answered(typedLogin, "AUTOCOMMIT"));
            assertEquals("false", answered(typedLogin, "USE_CACHED_RESULT"));
            assertEquals("3", answered(typedLogin, "WEEK_START"));

            // A text parameter holds the text of a number or of a boolean.
            final ObjectNode textFromOthers = parameters();
            textFromOthers.put("QUERY_TAG", 42);
            token = rawLogin(endpoint, textFromOthers);
            assertEquals("QUERY_TAG|42||SESSION|STRING", rawShown(endpoint, token, "QUERY_TAG"));
            textFromOthers.put("QUERY_TAG", true);
            token = rawLogin(endpoint, textFromOthers);
            assertEquals("QUERY_TAG|true||SESSION|STRING", rawShown(endpoint, token, "QUERY_TAG"));
            assertEquals(List.of(), failedStatements(engine));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void whatNoParameterTakesIsLeftOutOfALoginThatStandsAndNoStatementFails() {
        final DatabaseEngine engine = new DatabaseEngine();
        try (SnowflakeDirectEndpoint endpoint = SnowflakeDirectEndpoint.of(engine)) {
            final ObjectNode parameters = parameters();
            // No parameter of the session.
            parameters.put("NO_SUCH_PARAMETER", "x");
            // Text no boolean or number reads, and a number that is not whole or not of 32 bits.
            parameters.put("USE_CACHED_RESULT", "perhaps");
            parameters.put("ABORT_DETACHED_QUERY", 1);
            parameters.put("WEEK_START", "many");
            parameters.put("ROWS_PER_RESULTSET", 2.5);
            parameters.put("LOCK_TIMEOUT", "99999999999");
            // A value of the parameter's kind outside its range or its vocabulary.
            parameters.put("WEEK_OF_YEAR_POLICY", 7);
            parameters.put("TRACE_LEVEL", "LOUD");
            parameters.put("TIMEZONE", "Nowhere/Zone");
            // A parameter that takes no value at all, and values that are none.
            parameters.put("AUTOCOMMIT_API_SUPPORTED", true);
            parameters.putNull("DATE_OUTPUT_FORMAT");
            parameters.putArray("TIME_OUTPUT_FORMAT").add("HH24");
            // The parameters beside them are set.
            parameters.put("QUERY_TAG", "kept");
            final String token = rawLogin(endpoint, parameters);
            assertEquals(List.of(), rawRows(endpoint, token, "SHOW PARAMETERS LIKE 'NO_SUCH_PARAMETER'"));
            assertEquals("USE_CACHED_RESULT|true|true||BOOLEAN", rawShown(endpoint, token, "USE_CACHED_RESULT"));
            assertEquals("ABORT_DETACHED_QUERY|false|false||BOOLEAN",
                rawShown(endpoint, token, "ABORT_DETACHED_QUERY"));
            assertEquals("WEEK_START|0|0||NUMBER", rawShown(endpoint, token, "WEEK_START"));
            assertEquals("ROWS_PER_RESULTSET|0|0||NUMBER", rawShown(endpoint, token, "ROWS_PER_RESULTSET"));
            assertEquals("LOCK_TIMEOUT|43200|43200||NUMBER", rawShown(endpoint, token, "LOCK_TIMEOUT"));
            assertEquals("WEEK_OF_YEAR_POLICY|0|0||NUMBER", rawShown(endpoint, token, "WEEK_OF_YEAR_POLICY"));
            assertEquals("TRACE_LEVEL|OFF|OFF||STRING", rawShown(endpoint, token, "TRACE_LEVEL"));
            // The zone stays the one a session that names none runs in.
            assertEquals(rawShown(endpoint, rawLogin(endpoint, parameters()), "TIMEZONE"),
                rawShown(endpoint, token, "TIMEZONE"));
            assertEquals("AUTOCOMMIT_API_SUPPORTED|true|true||BOOLEAN",
                rawShown(endpoint, token, "AUTOCOMMIT_API_SUPPORTED"));
            assertEquals("DATE_OUTPUT_FORMAT|YYYY-MM-DD|YYYY-MM-DD||STRING",
                rawShown(endpoint, token, "DATE_OUTPUT_FORMAT"));
            assertEquals("TIME_OUTPUT_FORMAT|HH24:MI:SS|HH24:MI:SS||STRING",
                rawShown(endpoint, token, "TIME_OUTPUT_FORMAT"));
            assertEquals("QUERY_TAG|kept||SESSION|STRING", rawShown(endpoint, token, "QUERY_TAG"));
            // Each failed statement is logged as an error with its stack: the login ran none.
            assertEquals(List.of(), failedStatements(engine));
        } finally {
            engine.shutdown();
        }
    }

    /** The statements the engine's query history holds as failed. */
    private static List<String> failedStatements(final DatabaseEngine engine) {
        final List<String> failed = new ArrayList<String>();
        for (final QueryHistory query : engine.getCatalog().getQueryHistory().getAllHistory()) {
            if (!"SUCCESS".equals(query.getStatus())) {
                failed.add(query.getQueryText());
            }
        }
        return failed;
    }

    @Test
    public void whatALoginSetsIsNoStatementOfTheSession() throws SQLException {
        final Properties properties = login();
        properties.put("WEEK_START", "3");
        properties.put("db", "no_such_database");
        properties.put("schema", "no_such_schema");
        properties.put("warehouse", "no_such_warehouse");
        try (Connection connection = DriverManager.getConnection(url, properties);
             Statement statement = connection.createStatement()) {
            assertEquals("WEEK_START|3|0|SESSION|NUMBER", shown(statement, "WEEK_START"));
            statement.execute("CREATE DATABASE login_history");
            final List<String> ran = new ArrayList<String>();
            try (ResultSet rs = statement.executeQuery("SELECT query_text FROM"
                    + " TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION()) ORDER BY start_time")) {
                while (rs.next()) {
                    ran.add(rs.getString(1).split(" ")[0]);
                }
            }
            assertEquals("SHOW, CREATE, SELECT", String.join(", ", ran));
        }
    }
}
