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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Serves the Workbench, the server's own browser page, under {@code /ui/}: a fixed set of files from the engine's
 * jar, each under its own content type. It is registered only where {@code http.ui.enabled} is set. The page runs
 * what it runs through the API as any client does, in sessions it opens, so it reaches nothing a driver does not.
 */
final class WorkbenchHandler implements HttpHandler {

    /** Where the page is served. */
    static final String CONTEXT = "/ui";

    private static final String RESOURCES = "/dev/frostlake/http/ui/";

    /** The page's files, each with the type it is served as: a name that is none of them is no file. */
    private static final Map<String, String> FILES = files();

    /**
     * What the page may load and reach: its own files, and the API of the server it came from - no other, whatever a
     * link to the page asks for. Nothing inline, no plug-ins, and no other page may frame it.
     */
    private static final String POLICY = "default-src 'self'; connect-src 'self'; img-src 'self' data: blob:; "
        + "object-src 'none'; base-uri 'none'; frame-ancestors 'none'";

    private static Map<String, String> files() {
        final Map<String, String> files = new LinkedHashMap<String, String>();
        files.put("index.html", "text/html; charset=utf-8");
        files.put("app.css", "text/css; charset=utf-8");
        files.put("app.js", "text/javascript; charset=utf-8");
        return files;
    }

    @Override
    public void handle(final HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod()) && !"HEAD".equals(exchange.getRequestMethod())) {
            HttpResponses.methodNotAllowed(exchange);
            return;
        }
        final String path = exchange.getRequestURI().getPath();
        if (CONTEXT.equals(path)) {
            // The page's files are named beside it, so it is served under the directory.
            exchange.getResponseHeaders().set("Location", CONTEXT + "/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }
        if (!path.startsWith(CONTEXT + "/")) {
            // Another path that begins with the same letters: /uix.
            HttpResponses.send(exchange, 404, "{\"error\":\"Not found\"}");
            return;
        }
        final String rest = path.substring(CONTEXT.length() + 1);
        final String name = rest.isEmpty() ? "index.html" : rest;
        final String type = FILES.get(name);
        final byte[] content = type == null ? null : read(name);
        if (content == null) {
            HttpResponses.send(exchange, 404, "{\"error\":\"Not found\"}");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Content-Security-Policy", POLICY);
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, content.length);
        final OutputStream out = exchange.getResponseBody();
        out.write(content);
        out.close();
    }

    /** One of the page's files, or null where the jar holds none of that name. */
    private static byte[] read(final String name) throws IOException {
        try (final InputStream in = WorkbenchHandler.class.getResourceAsStream(RESOURCES + name)) {
            if (in == null) {
                return null;
            }
            final ByteArrayOutputStream content = new ByteArrayOutputStream();
            final byte[] buffer = new byte[8192];
            int read = in.read(buffer);
            while (read > 0) {
                content.write(buffer, 0, read);
                read = in.read(buffer);
            }
            return content.toByteArray();
        }
    }
}
