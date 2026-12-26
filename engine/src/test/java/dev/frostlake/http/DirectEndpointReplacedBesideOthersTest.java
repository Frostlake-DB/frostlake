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

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.jdbc.DatabaseDriver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An engine registered anew under a direct name gets a new endpoint, and the old endpoint's sessions are ended, which
 * waits for the requests they run. The endpoints of the other names are found meanwhile: nothing that waits is done
 * holding what every name's lookup takes.
 *
 * <p>The request the ending waits for stands in a function of the test's own, so the class is embedded-only.
 */
public class DirectEndpointReplacedBesideOthersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SERVER = "https://frostlake.invalid";

    private static volatile CountDownLatch standing;
    private static volatile CountDownLatch goesOn;

    private final List<String> directNames = new ArrayList<String>();
    private final List<DatabaseEngine> engines = new ArrayList<DatabaseEngine>();
    private final List<SnowflakeDirectEndpoint> endpoints = new ArrayList<SnowflakeDirectEndpoint>();
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

    /** What the running request's function does: it stands until the test lets it go on. */
    public static int stand() throws InterruptedException {
        standing.countDown();
        if (!goesOn.await(300, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the standing request was never let go on");
        }
        return 1;
    }

    @AfterEach
    public void release() {
        if (goesOn != null) {
            goesOn.countDown();
        }
        for (final SnowflakeDirectEndpoint endpoint : endpoints) {
            endpoint.close();
        }
        for (final String name : directNames) {
            final DatabaseEngine engine = DatabaseDriver.unregisterDirectEngine(name);
            if (engine != null && !engines.contains(engine)) {
                engines.add(engine);
            }
        }
        for (final DatabaseEngine engine : engines) {
            engine.shutdown();
        }
    }

    private String directName() {
        final String name = "replaced_beside_" + UUID.randomUUID().toString().replace("-", "");
        directNames.add(name);
        return name;
    }

    private static JsonNode post(final SnowflakeDirectEndpoint endpoint, final String path, final String token,
                                 final ObjectNode body) {
        final Map<String, List<String>> headers = new HashMap<String, List<String>>();
        headers.put("Content-Type", Collections.singletonList("application/json"));
        if (token != null) {
            headers.put("authorization", Collections.singletonList("Snowflake Token=\"" + token + "\""));
        }
        return MAPPER.readTree(endpoint.answer(URI.create(SERVER + path), headers,
            MAPPER.writeValueAsBytes(body)).getBody());
    }

    private static String login(final SnowflakeDirectEndpoint endpoint) {
        final ObjectNode body = MAPPER.createObjectNode();
        final ObjectNode data = body.putObject("data");
        data.put("LOGIN_NAME", "frostlake");
        data.put("PASSWORD", "frostlake");
        data.putObject("SESSION_PARAMETERS").put("JDBC_QUERY_RESULT_FORMAT", "JSON");
        final JsonNode answer = post(endpoint, "/session/v1/login-request", null, body);
        assertTrue(answer.path("success").asBoolean(), answer.toString());
        return answer.path("data").path("token").asString();
    }

    private static JsonNode statement(final SnowflakeDirectEndpoint endpoint, final String token, final String sql) {
        final ObjectNode body = MAPPER.createObjectNode();
        body.put("sqlText", sql);
        body.put("sequenceId", 1);
        return post(endpoint, "/queries/v1/query-request", token, body);
    }

    private Thread thread(final String name, final Runnable work) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    work.run();
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        }, name);
        thread.setDaemon(true);
        return thread;
    }

    /** Waits until the thread blocks on a lock or ends. */
    private static void awaitBlockedOrDone(final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            final Thread.State state = thread.getState();
            if (state == Thread.State.TERMINATED || state == Thread.State.BLOCKED) {
                return;
            }
            Thread.yield();
        }
    }

    @Test
    public void anotherNamesEndpointIsFoundWhileAReplacedOnesSessionsEnd() throws InterruptedException {
        standing = new CountDownLatch(1);
        goesOn = new CountDownLatch(1);
        final String replacedName = directName();
        final String otherName = directName();
        engines.add(DatabaseDriver.directEngine(replacedName));
        final DatabaseEngine otherEngine = DatabaseDriver.directEngine(otherName);
        final SnowflakeDirectEndpoint first = SnowflakeDirectEndpoint.direct(replacedName);
        endpoints.add(first);
        final String token = login(first);
        for (final String sql : new String[] {
            "CREATE DATABASE stand_db",
            "USE SCHEMA stand_db.PUBLIC",
            "CREATE FUNCTION stand() RETURNS INT LANGUAGE JAVA HANDLER = 'S.f' AS $$ class S { public static int"
                + " f() throws Exception { return dev.frostlake.http.DirectEndpointReplacedBesideOthersTest.stand();"
                + " } } $$",
        }) {
            final JsonNode answer = statement(first, token, sql);
            assertTrue(answer.path("success").asBoolean(), answer.toString());
        }
        // A request of the old endpoint's session is running.
        final Thread request = thread("request-of-the-old-endpoint", new Runnable() {
            @Override
            public void run() {
                statement(first, token, "SELECT stand()");
            }
        });
        request.start();
        BoundedWait.await(standing);
        // Another engine takes the name: the next lookup ends the old endpoint's sessions, behind that request.
        DatabaseDriver.unregisterDirectEngine(replacedName);
        DatabaseDriver.directEngine(replacedName);
        final AtomicReference<SnowflakeDirectEndpoint> second = new AtomicReference<SnowflakeDirectEndpoint>();
        final Thread replacing = thread("looks-up-the-replaced-name", new Runnable() {
            @Override
            public void run() {
                second.set(SnowflakeDirectEndpoint.direct(replacedName));
            }
        });
        replacing.start();
        awaitBlockedOrDone(replacing);
        final AtomicReference<SnowflakeDirectEndpoint> beside = new AtomicReference<SnowflakeDirectEndpoint>();
        final CountDownLatch found = new CountDownLatch(1);
        final Thread other = thread("looks-up-another-name", new Runnable() {
            @Override
            public void run() {
                beside.set(SnowflakeDirectEndpoint.direct(otherName));
                found.countDown();
            }
        });
        other.start();
        BoundedWait.await(found);
        endpoints.add(beside.get());
        assertSame(otherEngine, beside.get().getEngine());
        assertTrue(replacing.isAlive(), "the old endpoint's sessions still wait for their request");
        goesOn.countDown();
        BoundedWait.join(request);
        BoundedWait.join(replacing);
        BoundedWait.join(other);
        assertNull(failure.get());
        endpoints.add(second.get());
        assertNotSame(first, second.get());
    }
}
