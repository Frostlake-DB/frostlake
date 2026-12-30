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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Under which names a server that serves its own page takes that page's requests, where it listens beyond this
 * machine and so cannot tell its own names from others: a name somebody else owns may point at it.
 */
public class RequestGuardOwnPageTest {

    /** The status a page of {@code http://host} gets for a request it sends to the host it was loaded from. */
    private static int answered(final String host, final String configured, final List<String> listed)
            throws IOException {
        final RequestGuard guard = new RequestGuard(InetAddress.getByName("0.0.0.0"), configured, listed, true);
        // The rule alone is under test: the server that asks it listens on this machine only.
        final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", new HttpHandler() {
            @Override
            public void handle(final HttpExchange exchange) throws IOException {
                if (!guard.answered(exchange, true)) {
                    HttpResponses.send(exchange, 200, "{}");
                }
            }
        });
        server.start();
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getAddress().getPort())) {
            socket.getOutputStream().write(("POST /api/execute HTTP/1.1\r\nHost: " + host + "\r\nOrigin: http://" + host
                + "\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")
                .getBytes(StandardCharsets.UTF_8));
            final String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return Integer.parseInt(answer.split(" ")[1]);
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void thePageIsAnsweredUnderANameOnlyTheServerHas() throws IOException {
        for (final String host : Arrays.asList("localhost:18082", "LOCALHOST", "127.0.0.1:18082", "192.168.1.20:18082",
                "10.0.0.7", "[::1]:18082", "[fd00::12]:18082", "db.internal:18082")) {
            assertEquals(200, answered(host, "db.internal", Collections.<String>emptyList()), host);
        }
    }

    @Test
    public void thePageIsRefusedUnderANameAnybodyMayPointAtTheServer() throws IOException {
        for (final String host : Arrays.asList("evil.example:18082", "evil.example", "192.168.1.20.evil.example",
                "1.2.3.400", "1.2.3", "a.b.c.d", "1.2.3.4x", "localhost.evil.example")) {
            assertEquals(403, answered(host, "0.0.0.0", Collections.<String>emptyList()), host);
        }
    }

    @Test
    public void aNameTheConfigurationListsIsAnswered() throws IOException {
        final List<String> listed = Collections.singletonList("http://warehouse.example:18082");
        assertEquals(200, answered("warehouse.example:18082", "0.0.0.0", listed));
        assertEquals(403, answered("warehouse.example:18083", "0.0.0.0", listed));
    }
}
