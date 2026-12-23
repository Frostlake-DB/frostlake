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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A driver's cancel names the statement it cancels by the id it sent that statement's request under. The cancel of a
 * statement that was answered meanwhile cancels nothing: the statement the session runs by then goes on. A cancel
 * that names the running statement, or one that waits for the session, ends that one; a cancel that names none ends
 * the one the session runs.
 */
public class SnowflakeAbortNamedRequestTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** A host that never resolves: the requests name it, and nothing connects to it. */
    private static final String SERVER = "https://frostlake.invalid";
    private static final String CANCELED = "SQL execution canceled";

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private DatabaseEngine engine;
    private SnowflakeDirectEndpoint endpoint;
    private String token;

    /** What the held statement's function calls: it tells the test it runs, and waits to be let on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        if (!release.await(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the held statement was never let on");
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        assumeFalse(LiveSnowflake.enabled(), "the endpoint under test is the embedded engine's");
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        engine = new DatabaseEngine();
        assertTrue(engine.execute("CREATE DATABASE d").isSuccess());
        assertTrue(engine.execute("""
            CREATE FUNCTION d.PUBLIC.hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) throws Exception {
                return dev.frostlake.http.SnowflakeAbortNamedRequestTest.hold(x); } } $$""").isSuccess());
        endpoint = SnowflakeDirectEndpoint.of(engine);
        final ObjectNode body = MAPPER.createObjectNode();
        final ObjectNode data = body.putObject("data");
        data.put("LOGIN_NAME", "frostlake");
        data.put("PASSWORD", "frostlake");
        data.putObject("SESSION_PARAMETERS").put("JDBC_QUERY_RESULT_FORMAT", "JSON");
        final JsonNode answer = post("/session/v1/login-request", null, body);
        assertTrue(answer.path("success").asBoolean(), answer.toString());
        token = answer.path("data").path("token").asString();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (release != null) {
            release.countDown();
        }
        if (endpoint != null) {
            endpoint.close();
        }
        if (engine != null) {
            engine.shutdown();
        }
    }

    private JsonNode post(final String path, final String sessionToken, final ObjectNode body) {
        final Map<String, List<String>> headers = new HashMap<String, List<String>>();
        headers.put("Content-Type", Collections.singletonList("application/json"));
        if (sessionToken != null) {
            headers.put("authorization", Collections.singletonList("Snowflake Token=\"" + sessionToken + "\""));
        }
        final SnowflakeDirectResponse response = endpoint.answer(URI.create(SERVER + path), headers,
            MAPPER.writeValueAsBytes(body));
        assertEquals(200, response.getStatus());
        return MAPPER.readTree(response.getBody());
    }

    /** A statement's answer, sent under a request id as the driver sends it. */
    private JsonNode statement(final String requestId, final String sql) {
        final ObjectNode body = MAPPER.createObjectNode();
        body.put("sqlText", sql);
        body.put("sequenceId", 1);
        return post("/queries/v1/query-request?requestId=" + requestId, token, body);
    }

    /** A cancel as the driver sends it: under an id of its own, naming the statement's request in its body. */
    private void abort(final String named) {
        final ObjectNode body = MAPPER.createObjectNode();
        body.put("sqlText", "SELECT d.PUBLIC.hold(1)");
        if (named != null) {
            body.put("requestId", named);
        }
        final JsonNode answer = post("/queries/v1/abort-request?requestId=the-cancels-own-id", token, body);
        assertTrue(answer.path("success").asBoolean(), answer.toString());
    }

    /** Sends the held statement under a request id on a thread of its own, and waits until its function runs. */
    private Thread heldStatement(final String requestId, final AtomicReference<JsonNode> answer)
            throws InterruptedException {
        final Thread running = new Thread(new Runnable() {
            @Override
            public void run() {
                answer.set(statement(requestId, "SELECT d.PUBLIC.hold(1) AS HELD"));
            }
        });
        running.setDaemon(true);
        running.start();
        assertTrue(reached.await(30, TimeUnit.SECONDS), "the held statement never ran");
        return running;
    }

    private static JsonNode answered(final Thread running, final AtomicReference<JsonNode> answer)
            throws InterruptedException {
        release.countDown();
        running.join(30_000);
        assertFalse(running.isAlive(), "the held statement was never answered");
        assertNotNull(answer.get());
        return answer.get();
    }

    /** Whether a request's thread stands before its session, which another request of the session holds. */
    private static boolean waitsForItsSession(final Thread request) {
        if (request.getState() != Thread.State.BLOCKED) {
            return false;
        }
        final StackTraceElement[] frames = request.getStackTrace();
        return frames.length > 0 && "executeInSession".equals(frames[0].getMethodName());
    }

    @Test
    public void theCancelOfAStatementAnsweredMeanwhileLeavesTheRunningOneAlone() throws InterruptedException {
        final JsonNode earlier = statement("request-1", "SELECT 1 AS ONE");
        assertTrue(earlier.path("success").asBoolean(), earlier.toString());
        final AtomicReference<JsonNode> answer = new AtomicReference<JsonNode>();
        final Thread running = heldStatement("request-2", answer);

        abort("request-1");

        final JsonNode held = answered(running, answer);
        assertTrue(held.path("success").asBoolean(), held.toString());
        assertEquals("1", held.path("data").path("rowset").path(0).path(0).asString());
    }

    @Test
    public void theCancelThatNamesTheRunningStatementEndsIt() throws InterruptedException {
        final AtomicReference<JsonNode> answer = new AtomicReference<JsonNode>();
        final Thread running = heldStatement("request-2", answer);

        abort("request-2");

        final JsonNode held = answered(running, answer);
        assertFalse(held.path("success").asBoolean(), held.toString());
        assertEquals(CANCELED, held.path("message").asString());
        final JsonNode next = statement("request-3", "SELECT 3 AS THREE");
        assertTrue(next.path("success").asBoolean(), "the session runs its next statement: " + next);
    }

    @Test
    public void theCancelThatNamesAStatementWaitingForTheSessionEndsThatOneAlone() throws InterruptedException {
        final AtomicReference<JsonNode> answer = new AtomicReference<JsonNode>();
        final Thread running = heldStatement("request-2", answer);
        final AtomicReference<JsonNode> waitingAnswer = new AtomicReference<JsonNode>();
        final Thread waiting = new Thread(new Runnable() {
            @Override
            public void run() {
                waitingAnswer.set(statement("request-3", "SELECT 3 AS THREE"));
            }
        });
        waiting.setDaemon(true);
        waiting.start();
        // The second request waits for the session, which runs one request at a time.
        for (int attempt = 0; !waitsForItsSession(waiting); attempt++) {
            assertTrue(attempt < 30_000 && waiting.isAlive(), "the second request never waited for the session");
            Thread.sleep(1L);
        }

        abort("request-3");

        final JsonNode held = answered(running, answer);
        assertTrue(held.path("success").asBoolean(), held.toString());
        waiting.join(30_000);
        assertFalse(waiting.isAlive(), "the waiting statement was never answered");
        assertFalse(waitingAnswer.get().path("success").asBoolean(), waitingAnswer.get().toString());
        assertEquals(CANCELED, waitingAnswer.get().path("message").asString());
    }

    @Test
    public void aCancelThatNamesNoStatementEndsTheRunningOne() throws InterruptedException {
        final AtomicReference<JsonNode> answer = new AtomicReference<JsonNode>();
        final Thread running = heldStatement("request-2", answer);

        abort(null);

        final JsonNode held = answered(running, answer);
        assertFalse(held.path("success").asBoolean(), held.toString());
        assertEquals(CANCELED, held.path("message").asString());
    }
}
