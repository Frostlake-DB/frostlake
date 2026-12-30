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

import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Workbench, the server's own browser page ({@code http.ui.enabled}): it is served under {@code /ui/} only
 * where the property is set, nothing but its own files is, and a request the page sends from the server's own
 * origin is answered where any other origin is still refused.
 */
public class WorkbenchPageTest {

    private static final String SELECT_ONE = "{\"sql\":\"SELECT 1\"}";

    private static DatabaseHttpServer withPage;
    private static DatabaseHttpServer without;
    private static int pagePort;
    private static int plainPort;
    private static final HttpClient CLIENT = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private static int freePort() throws IOException {
        try (final ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @BeforeAll
    public static void startServers() throws IOException {
        pagePort = freePort();
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(pagePort));
        config.setProperty(EngineConfig.PROP_HTTP_UI_ENABLED, "true");
        withPage = new DatabaseHttpServer(config);
        withPage.start();
        plainPort = freePort();
        final EngineConfig plain = new EngineConfig();
        plain.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(plainPort));
        without = new DatabaseHttpServer(plain);
        without.start();
    }

    @AfterAll
    public static void stopServers() {
        if (withPage != null) {
            withPage.stop();
        }
        if (without != null) {
            without.stop();
        }
    }

    private static HttpResponse<String> send(final int port, final String method, final String path,
                                             final String body, final String... headers) throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i + 1 < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String header(final HttpResponse<String> answer, final String name) {
        return answer.headers().firstValue(name).orElse(null);
    }

    @Test
    public void thePageAndItsFilesAreServed() throws Exception {
        final HttpResponse<String> page = send(pagePort, "GET", "/ui/", null);
        assertEquals(200, page.statusCode());
        assertEquals("text/html; charset=utf-8", header(page, "Content-Type"));
        assertTrue(page.body().contains("<title>Frostlake Workbench</title>"), "the page itself");
        assertEquals(page.body(), send(pagePort, "GET", "/ui/index.html", null).body());

        final HttpResponse<String> script = send(pagePort, "GET", "/ui/app.js", null);
        assertEquals(200, script.statusCode());
        assertEquals("text/javascript; charset=utf-8", header(script, "Content-Type"));
        assertTrue(script.body().contains("/api/execute"), "the page runs statements through the API");

        final HttpResponse<String> style = send(pagePort, "GET", "/ui/app.css", null);
        assertEquals(200, style.statusCode());
        assertEquals("text/css; charset=utf-8", header(style, "Content-Type"));
    }

    @Test
    public void thePageLoadsNothingButItsOwnFiles() throws Exception {
        final HttpResponse<String> page = send(pagePort, "GET", "/ui/", null);
        final String policy = header(page, "Content-Security-Policy");
        assertTrue(policy.contains("default-src 'self'"), policy);
        assertTrue(policy.contains("frame-ancestors 'none'"), policy);
        // The password a user types goes to this server, whatever the link that opened the page says.
        assertTrue(policy.contains("connect-src 'self';"), policy);
        assertEquals("nosniff", header(page, "X-Content-Type-Options"));
        assertFalse(page.body().contains("<script>"), "no inline script, which the policy would not run");
        assertFalse(page.body().contains("style=\""), "no inline style either");
    }

    @Test
    public void theDirectoryIsWhereThePageLives() throws Exception {
        final HttpResponse<String> bare = send(pagePort, "GET", "/ui", null);
        assertEquals(302, bare.statusCode());
        assertEquals("/ui/", header(bare, "Location"));
    }

    @Test
    public void nothingElseIsServedFromTheJar() throws Exception {
        assertEquals(404, send(pagePort, "GET", "/ui/missing.js", null).statusCode());
        assertEquals(404, send(pagePort, "GET", "/ui/sub/app.js", null).statusCode());
        assertEquals(404, send(pagePort, "GET", "/ui/%2e%2e/%2e%2e/%2e%2e/frostlake-version.properties", null)
            .statusCode());
        assertEquals(404, send(pagePort, "GET", "/ui/WorkbenchHandler.class", null).statusCode());
        assertEquals(404, send(pagePort, "GET", "/uix", null).statusCode());
        assertEquals(405, send(pagePort, "POST", "/ui/", "x").statusCode());
    }

    @Test
    public void aServerNotAskedToServesNoPage() throws Exception {
        assertEquals(404, send(plainPort, "GET", "/ui/", null).statusCode());
        assertEquals(404, send(plainPort, "GET", "/ui/app.js", null).statusCode());
    }

    @Test
    public void thePagesOwnRequestsAreAnswered() throws Exception {
        final String own = "http://localhost:" + pagePort;
        final HttpResponse<String> answer = send(pagePort, "POST", "/api/execute", SELECT_ONE,
            "Content-Type", "application/json", "Origin", own);
        assertEquals(200, answer.statusCode());
        assertTrue(answer.body().contains("\"success\":true"), answer.body());
        assertEquals(200, send(pagePort, "POST", "/api/sessions", "{}", "Content-Type", "application/json",
            "Origin", own).statusCode());
    }

    @Test
    public void anotherOriginIsStillRefused() throws Exception {
        assertEquals(403, send(pagePort, "POST", "/api/execute", SELECT_ONE, "Content-Type", "application/json",
            "Origin", "http://elsewhere.example").statusCode());
        // The same host under another port is another origin: a page some other server on this machine serves.
        assertEquals(403, send(pagePort, "POST", "/api/execute", SELECT_ONE, "Content-Type", "application/json",
            "Origin", "http://localhost:" + plainPort).statusCode());
    }

    @Test
    public void aServerWithoutThePageAnswersNoOriginOfItsOwn() throws Exception {
        assertEquals(403, send(plainPort, "POST", "/api/execute", SELECT_ONE, "Content-Type", "application/json",
            "Origin", "http://localhost:" + plainPort).statusCode());
    }
}
