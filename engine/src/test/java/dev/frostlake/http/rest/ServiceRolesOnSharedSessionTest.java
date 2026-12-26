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
package dev.frostlake.http.rest;

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.http.SessionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The listing of a service's roles switches its session to the path's schema, lists, and switches back. On a session
 * its client keeps, another request of that session sent meanwhile runs after the listing, not between its
 * statements: the listing reads the path's schema, and the other request's own change of the session stays.
 *
 * <p>The other request is started by an engine of the test's own, at the moment the listing has switched the schema,
 * so the class is embedded-only.
 */
public class ServiceRolesOnSharedSessionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SPEC = """
        spec:
          containers:
          - name: main
            image: /svc_db/s/repo/app:1
          endpoints:
          - name: api
            port: 8080
        serviceRoles:
        - name: viewer
          endpoints:
          - api
        """;

    private ConcurrentDatabaseEngine engine;
    private SessionContext shared;
    private volatile Thread listing;
    private volatile Thread other;
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

    @BeforeEach
    public void setUp() {
        engine = new ConcurrentDatabaseEngine() {
            @Override
            public ExecutionResult execute(final String sql, final SessionContext session) {
                final ExecutionResult result = super.execute(sql, session);
                final Thread beside = other;
                if (beside != null && Thread.currentThread() == listing && sql.startsWith("USE SCHEMA")) {
                    // The listing has switched the session's schema: another request of the session comes now.
                    other = null;
                    beside.start();
                    awaitBlockedOrDone(beside);
                }
                return result;
            }
        };
        shared = engine.createSession();
        for (final String sql : new String[] {
            "CREATE DATABASE svc_db",
            "CREATE SCHEMA svc_db.s",
            "CREATE SCHEMA svc_db.home",
            "CREATE SCHEMA svc_db.elsewhere",
            "CREATE COMPUTE POOL roles_pool MIN_NODES = 1 MAX_NODES = 1 INSTANCE_FAMILY = CPU_X64_XS",
            "CREATE SERVICE svc_db.s.svc IN COMPUTE POOL roles_pool FROM SPECIFICATION $$" + SPEC + "$$",
            "USE SCHEMA svc_db.home",
        }) {
            assertTrue(engine.execute(sql, shared).isSuccess(), sql);
        }
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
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

    private RestResponse get(final String path) {
        final RestRouteMatch match = RestApi.router().match("GET", RestPath.ofRequest(path));
        final RestCall call = new RestCall(match.route().operationId(), "GET", match.parameters(),
            Collections.<String, String>emptyMap(), new HashMap<String, String>(), new byte[0], "request",
            new RestSql(engine, shared), new RestContext(engine, new RestResults(1000L, 1000L)));
        return match.route().resource().handle(call);
    }

    @Test
    public void aRequestSentWhileTheRolesAreListedRunsAfterTheListing() throws InterruptedException {
        final Thread beside = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!engine.execute("USE SCHEMA svc_db.elsewhere", shared).isSuccess()) {
                        failure.compareAndSet(null, new AssertionError("the other request was refused"));
                    }
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        }, "other-request-of-the-session");
        beside.setDaemon(true);
        listing = Thread.currentThread();
        other = beside;
        final RestResponse response = get("/api/v2/databases/svc_db/schemas/s/services/svc/roles");
        BoundedWait.join(beside);
        assertNull(failure.get());
        assertNull(other, "the other request was sent while the roles were listed");
        final JsonNode roles = MAPPER.readTree(response.bodyFor("request"));
        assertEquals(200, response.getStatus(), roles.toString());
        final StringBuilder names = new StringBuilder();
        for (final JsonNode role : roles) {
            names.append(names.length() == 0 ? "" : ",").append(role.path("name").asString());
        }
        assertEquals("ALL_ENDPOINTS_USAGE,VIEWER", names.toString());
        // The other request ran once the listing had put the session back: what it chose stays.
        assertEquals("ELSEWHERE", shared.getCurrentSchema());
    }

    @Test
    public void theListingLeavesTheSessionWhereItWas() {
        final RestResponse response = get("/api/v2/databases/svc_db/schemas/s/services/svc/roles");
        assertEquals(200, response.getStatus());
        assertEquals("SVC_DB", shared.getCurrentDatabase());
        assertEquals("HOME", shared.getCurrentSchema());
    }
}
