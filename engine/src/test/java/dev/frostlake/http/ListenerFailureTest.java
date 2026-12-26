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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A server whose listener can no longer accept does not go on looking like one. The thread a listener accepts
 * connections on is the JDK server's own; an Error ends it - a heap that ran out - and the port would stay open with
 * every client waiting for an answer that never comes. The server closes its ports instead, so a client is refused at
 * once, keeps what ended the listener, and tells the application, which alone decides about its process: the engine
 * and its sessions are left as they were. Engine only: the server under test is the local one.
 */
public class ListenerFailureTest {

    private static final String GROUP = "frostlake-http-listeners-";
    private static final String STORE_PASSWORD = "frostlake";

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

    private static EngineConfig onAFreePort() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        return config;
    }

    private int health(final int port) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + port + "/api/health"))
            .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    /** Sends the request whose answer the armed dispatcher does not live to note; the answer itself may be cut. */
    private void lastRequest(final int port) throws InterruptedException {
        try {
            health(port);
        } catch (final IOException ignored) {
            // The dispatcher may end, and the server close the connection, before the answer is read whole.
        }
    }

    private static void assertRefused(final int port) {
        assertThrows(ConnectException.class, new Executable() {
            @Override
            public void execute() throws IOException {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                }
            }
        }, "port " + port + " still accepts");
    }

    @Test
    public void aListenerEndedByAnErrorClosesItsPortAndTellsTheApplication() throws Exception {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final DatabaseHttpServer server = new DatabaseHttpServer(onAFreePort());
        final CountDownLatch told = new CountDownLatch(1);
        final AtomicReference<DatabaseHttpServer> toldServer = new AtomicReference<DatabaseHttpServer>();
        final AtomicReference<Throwable> toldCause = new AtomicReference<Throwable>();
        final AtomicReference<String> toldOn = new AtomicReference<String>();
        server.setFailureHandler(new ServerFailureHandler() {
            @Override
            public void serverFailed(final DatabaseHttpServer failed, final Throwable cause) {
                toldServer.set(failed);
                toldCause.set(cause);
                toldOn.set(Thread.currentThread().getThreadGroup().getName());
                told.countDown();
            }
        });
        server.start();
        try {
            final int port = server.getPort();
            final SessionContext session = server.getEngine().createSession();
            server.getEngine().execute("CREATE DATABASE kept_db", session);
            server.getEngine().execute("CREATE TABLE kept_db.public.t AS SELECT 7 AS k", session);
            assertEquals(200, health(port));
            assertNull(server.getFailure());
            final OutOfMemoryError exhausted = new OutOfMemoryError("Java heap space");
            try (DispatcherFault armed = DispatcherFault.arm(GROUP + port, exhausted)) {
                lastRequest(port);
                assertTrue(told.await(60, TimeUnit.SECONDS), "the application was never told");
            }
            assertSame(exhausted, server.getFailure());
            assertSame(exhausted, toldCause.get());
            assertSame(server, toldServer.get());
            assertEquals(GROUP + port, toldOn.get());
            // Told once the port is closed: a client is refused, not left to wait.
            assertRefused(port);
            // The engine is the application's still, its sessions and their data as they were.
            assertEquals("7", String.valueOf(server.getEngine().executeQuery("SELECT k FROM kept_db.public.t", session)
                .getRows().get(0).getValue(0)));
        } finally {
            server.stop();
        }
        assertTrue(server.getFailure() instanceof OutOfMemoryError, "a stop keeps what ended the listener");
    }

    @Test
    public void withoutAHandlerTheServerOnlyClosesItsPorts() throws Exception {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final DatabaseHttpServer server = new DatabaseHttpServer(onAFreePort());
        server.start();
        try {
            final int port = server.getPort();
            final StackOverflowError fault = new StackOverflowError();
            try (DispatcherFault armed = DispatcherFault.arm(GROUP + port, fault)) {
                lastRequest(port);
                awaitFailure(server);
            }
            assertSame(fault, server.getFailure());
            assertRefused(port);
        } finally {
            server.stop();
        }
    }

    /** Waits until the server has kept what ended its listener and closed the listener's port. */
    private static void awaitFailure(final DatabaseHttpServer server) throws InterruptedException {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (server.getFailure() == null || accepts(server.getPort())) {
            assertTrue(System.nanoTime() < until, "the listener never ended");
            Thread.sleep(5);
        }
    }

    private static boolean accepts(final int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            return true;
        } catch (final IOException refused) {
            return false;
        }
    }

    @Test
    public void theOtherListenerClosesWithTheOneThatEnded() throws Exception {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final Path work = Files.createTempDirectory("fl-listener-tls");
        try {
            final Path keystore = work.resolve("server.p12");
            final Process keytool = new ProcessBuilder(
                Paths.get(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias",
                "frostlake", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=localhost",
                "-keystore", keystore.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASSWORD,
                "-keypass", STORE_PASSWORD).redirectErrorStream(true).start();
            keytool.getInputStream().readAllBytes();
            assertEquals(0, keytool.waitFor());
            final EngineConfig config = onAFreePort();
            final int tlsPort;
            try (ServerSocket free = new ServerSocket(0)) {
                tlsPort = free.getLocalPort();
            }
            config.setProperty(EngineConfig.PROP_HTTP_TLS_PORT, String.valueOf(tlsPort));
            config.setProperty(EngineConfig.PROP_HTTP_TLS_KEYSTORE, keystore.toString());
            config.setProperty(EngineConfig.PROP_HTTP_TLS_KEYSTORE_PASSWORD, STORE_PASSWORD);
            final DatabaseHttpServer server = new DatabaseHttpServer(config);
            server.start();
            try {
                assertTrue(accepts(server.getTlsPort()), "the TLS listener accepts");
                try (DispatcherFault armed = DispatcherFault.arm(GROUP + server.getPort(),
                        new OutOfMemoryError("Java heap space"))) {
                    lastRequest(server.getPort());
                    awaitFailure(server);
                }
                assertRefused(server.getPort());
                assertRefused(server.getTlsPort());
            } finally {
                server.stop();
            }
        } finally {
            for (final File file : work.toFile().listFiles()) {
                assertTrue(file.delete(), file.toString());
            }
            assertTrue(work.toFile().delete(), work.toString());
        }
    }

    @Test
    public void theDispatcherRunsInTheListenersGroupAndTheRequestThreadsBesideIt() throws Exception {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final DatabaseHttpServer server = new DatabaseHttpServer(onAFreePort());
        server.start();
        try {
            final int port = server.getPort();
            assertEquals(200, health(port));
            final List<String> listening = new ArrayList<String>();
            final List<String> serving = new ArrayList<String>();
            for (final Thread thread : Thread.getAllStackTraces().keySet()) {
                final ThreadGroup group = thread.getThreadGroup();
                if (group == null) {
                    continue;
                }
                if ((GROUP + port).equals(group.getName()) && !thread.getName().endsWith("-start")) {
                    listening.add(thread.getName());
                }
                if (thread.getName().startsWith("frostlake-http-" + port + "-")) {
                    serving.add(group.getName());
                }
            }
            // The thread the JDK server made as it started is the one an Error is watched on.
            assertEquals(1, listening.size(), listening.toString());
            // A request thread an Error ends is its request's loss, not the listener's.
            assertEquals(List.of(Thread.currentThread().getThreadGroup().getName()), serving);
            assertNull(server.getFailure());
        } finally {
            server.stop();
        }
        assertNull(server.getFailure(), "a stop the application asked for is no failure");
    }

    @Test
    public void aListenerThatCannotStartRefusesOnTheCallersThread() throws Exception {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final DatabaseHttpServer server = new DatabaseHttpServer(onAFreePort());
        server.start();
        try {
            assertEquals("server in wrong state", assertThrows(IllegalStateException.class, new Executable() {
                @Override
                public void execute() {
                    server.start();
                }
            }).getMessage());
            // The first start stands.
            assertEquals(200, health(server.getPort()));
            assertNull(server.getFailure());
            assertFalse(Thread.currentThread().isInterrupted());
        } finally {
            server.stop();
        }
    }
}
