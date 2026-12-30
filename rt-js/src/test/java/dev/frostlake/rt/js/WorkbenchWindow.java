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
package dev.frostlake.rt.js;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One browser window with the Workbench open: the page's own script over the few parts of a browser it uses
 * ({@code workbench-window.js}), sending its requests to a server. A request goes when the test lets it
 * ({@link #settle}), and windows made over one storage are windows of one browser.
 */
public final class WorkbenchWindow implements AutoCloseable {

    private final String origin;
    private final Map<String, String> shared;
    private final Map<String, String> own;
    private final String search;
    private final HttpClient client = HttpClient.newHttpClient();
    private final Context context;

    /**
     * @param port   the server's port on this machine
     * @param shared the browser's storage, which its windows share
     */
    WorkbenchWindow(final int port, final Map<String, String> shared) throws IOException {
        this(port, shared, new LinkedHashMap<String, String>(), "");
    }

    /**
     * @param port   the server's port on this machine
     * @param shared the browser's storage, which its windows share
     * @param own    the window's own storage, which a reload keeps
     * @param search what the page's address ends in, from its question mark on
     */
    WorkbenchWindow(final int port, final Map<String, String> shared, final Map<String, String> own,
                    final String search)
            throws IOException {
        this.own = own;
        this.search = search;
        this.origin = "http://localhost:" + port;
        this.shared = shared;
        this.context = Context.newBuilder("js").allowHostAccess(HostAccess.EXPLICIT)
            .option("engine.WarnInterpreterOnly", "false").build();
        context.getBindings("js").putMember("host", this);
        context.eval("js", read("/dev/frostlake/rt/js/workbench-window.js"));
        context.eval("js", read("/dev/frostlake/http/ui/app.js"));
        settle();
    }

    private static String read(final String resource) throws IOException {
        try (InputStream in = WorkbenchWindow.class.getResourceAsStream(resource)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Evaluates an expression in the window; its value as text. */
    String eval(final String script) {
        return String.valueOf(context.eval("js", script).as(Object.class));
    }

    /** Runs a step in the window and lets every request it leads to go to the server. */
    void act(final String script) {
        context.eval("js", script);
        settle();
    }

    /** Sends the window's requests, and those their answers lead to, until none is left that may go. */
    void settle() {
        boolean sent = true;
        while (sent) {
            sent = context.eval("js", "page.step()").asBoolean();
        }
    }

    @HostAccess.Export
    public String html() throws IOException {
        return read("/dev/frostlake/http/ui/index.html");
    }

    @HostAccess.Export
    public String search() {
        return search;
    }

    @HostAccess.Export
    public String origin() {
        return origin;
    }

    /** The window after a reload: its script runs anew over the same storage. */
    WorkbenchWindow reloaded(final int port) throws IOException {
        return new WorkbenchWindow(port, shared, own, search);
    }

    /** Sends one request, as a page of the server's own origin does. */
    @HostAccess.Export
    public WorkbenchAnswer send(final String method, final String path, final String body)
            throws IOException, InterruptedException {
        final HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(origin + path)).header("Origin", origin);
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.method(method, HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        }
        final HttpResponse<String> answer = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new WorkbenchAnswer(answer.statusCode(), answer.body());
    }

    private Map<String, String> storage(final boolean ofBrowser) {
        return ofBrowser ? shared : own;
    }

    @HostAccess.Export
    public String stored(final boolean ofBrowser, final String key) {
        return storage(ofBrowser).get(key);
    }

    @HostAccess.Export
    public void store(final boolean ofBrowser, final String key, final String value) {
        if (value == null) {
            storage(ofBrowser).remove(key);
        } else {
            storage(ofBrowser).put(key, value);
        }
    }

    @HostAccess.Export
    public int storedCount(final boolean ofBrowser) {
        return storage(ofBrowser).size();
    }

    @HostAccess.Export
    public String storedKey(final boolean ofBrowser, final int at) {
        final List<String> keys = new ArrayList<String>(storage(ofBrowser).keySet());
        return at < keys.size() ? keys.get(at) : null;
    }

    /** Runs a statement on the server in a session of its own, beside the window. */
    void send(final String sql) {
        try {
            send("POST", "/api/execute", "{\"sql\":\"" + sql + "\"}");
        } catch (final IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(stopped);
        }
    }

    /** Tells the window what another one stored, as the browser does. */
    void hear(final String key) {
        context.getBindings("js").putMember("heardKey", key);
        context.getBindings("js").putMember("heardValue", shared.get(key));
        act("page.fire('storage', heardKey, heardValue)");
    }

    @Override
    public void close() {
        context.close(true);
    }
}
