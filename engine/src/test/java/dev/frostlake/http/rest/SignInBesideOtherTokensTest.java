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
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.DatabaseHttpServer;
import dev.frostlake.http.SessionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With {@code http.authentication=password} a REST call whose Authorization value has no session yet signs in, which
 * waits for the engine while a statement holds it alone. The calls that carry another value are answered meanwhile
 * where they need nothing of the engine - a result handle is: one value's sign-in holds nothing the others' calls
 * take.
 *
 * <p>The statement that holds the engine stands in a function of the test's own, so the class is embedded-only.
 */
public class SignInBesideOtherTokensTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PASSWORD = "Right-Passw0rd-123";

    private static volatile CountDownLatch standing;
    private static volatile CountDownLatch goesOn;

    private final HttpClient client = HttpClient.newHttpClient();
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
    private DatabaseHttpServer server;
    private String baseUrl;

    /** What the holding statement's function does: it stands until the test lets it go on. */
    public static int stand() throws InterruptedException {
        standing.countDown();
        if (!goesOn.await(300, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the holding statement was never let go on");
        }
        return 1;
    }

    @BeforeEach
    public void startServer() throws IOException {
        standing = new CountDownLatch(1);
        goesOn = new CountDownLatch(1);
        final int port;
        try (final ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "password");
        // The statement that makes the sign-in wait holds the engine alone only where statements run one at a time.
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "false");
        server = new DatabaseHttpServer(config);
        server.start();
        baseUrl = "http://localhost:" + port;
        final ConcurrentDatabaseEngine engine = server.getEngine();
        for (final String sql : new String[] {
            "CREATE DATABASE sign_db",
            "CREATE TABLE sign_db.public.t (x INT)",
            "CREATE FUNCTION sign_db.public.stand() RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'S.f' AS $$ "
                + "class S { public"
                + " static int f() throws Exception { return"
                + " dev.frostlake.http.rest.SignInBesideOtherTokensTest.stand(); } } $$",
            "CREATE USER BOB PASSWORD = '" + PASSWORD + "'",
            "CREATE USER CAROL PASSWORD = '" + PASSWORD + "'",
        }) {
            assertTrue(engine.execute(sql, engine.getOrCreateSession("setup")).isSuccess(), sql);
        }
    }

    @AfterEach
    public void stopServer() {
        goesOn.countDown();
        if (server != null) {
            server.stop();
        }
    }

    private static String basic(final String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(final String path, final String user) throws Exception {
        return client.send(HttpRequest.newBuilder().uri(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(120))
            .header("Accept", "application/json").header("Authorization", basic(user)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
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

    /** Waits until a thread waits inside the engine's sign-in. */
    private static boolean awaitASignInWaiting() {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            for (final Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet()) {
                final Thread.State state = thread.getKey().getState();
                if (state != Thread.State.WAITING && state != Thread.State.BLOCKED) {
                    continue;
                }
                for (final StackTraceElement frame : thread.getValue()) {
                    if (ConcurrentDatabaseEngine.class.getName().equals(frame.getClassName())
                            && "signIn".equals(frame.getMethodName())) {
                        return true;
                    }
                }
            }
            Thread.yield();
        }
        return false;
    }

    @Test
    public void aResultHandleIsAnsweredWhileAnotherValueSignsIn() throws Exception {
        // One user has a session and a finished operation to fetch.
        final HttpResponse<String> accepted = get("/api/v2/databases?asyncExec=true", "BOB");
        assertEquals(202, accepted.statusCode(), accepted.body());
        final String handle = "/api/v2/results/" + MAPPER.readTree(accepted.body()).get("result_handler").asString();
        HttpResponse<String> fetched = get(handle, "BOB");
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (fetched.statusCode() == 202 && System.nanoTime() < deadline) {
            Thread.yield();
            fetched = get(handle, "BOB");
        }
        assertEquals(200, fetched.statusCode(), fetched.body());

        // A statement holds the engine alone and stands.
        final ConcurrentDatabaseEngine engine = server.getEngine();
        final SessionContext setup = engine.getOrCreateSession("setup");
        final Thread holder = thread("holds-the-engine", new Runnable() {
            @Override
            public void run() {
                if (!engine.execute("INSERT INTO sign_db.public.t SELECT sign_db.public.stand()", setup).isSuccess()) {
                    failure.compareAndSet(null, new AssertionError("the holding statement failed"));
                }
            }
        });
        holder.start();
        BoundedWait.await(standing);

        // Another user's first call signs in: it waits for the engine.
        final AtomicReference<HttpResponse<String>> signedIn = new AtomicReference<HttpResponse<String>>();
        final Thread first = thread("first-call-of-another-user", new Runnable() {
            @Override
            public void run() {
                try {
                    signedIn.set(get("/api/v2/databases", "CAROL"));
                } catch (final Exception failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        });
        first.start();
        assertTrue(awaitASignInWaiting(), "the first call of another user came to sign in");

        // The first user's handle is answered all the same.
        final HttpResponse<String> again = get(handle, "BOB");
        assertEquals(200, again.statusCode(), again.body());
        assertTrue(first.isAlive(), "the sign-in still waits for the engine");

        goesOn.countDown();
        BoundedWait.join(holder);
        BoundedWait.join(first);
        assertNull(failure.get());
        assertEquals(200, signedIn.get().statusCode(), signedIn.get().body());
    }
}
