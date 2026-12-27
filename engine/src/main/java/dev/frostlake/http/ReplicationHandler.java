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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.AccountIdentity;
import dev.frostlake.persistence.CopiedTable;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.replication.AccountName;
import dev.frostlake.replication.InProcessReplicationPeer;
import dev.frostlake.replication.ReplicationProtocol;
import dev.frostlake.replication.ReplicationRefusals;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

/**
 * Answers the servers of other accounts that replicate a database of this one (see {@link ReplicationProtocol}):
 * whether a database is a primary enabled for them, and a copy of it. A copy holds the tables' rows as they are
 * stored, whatever policies are set on them; so where the server asks for a sign-in the user has to be one the role
 * ACCOUNTADMIN is granted to.
 */
final class ReplicationHandler implements HttpHandler {

    private static final Logger logger = LoggerFactory.getLogger(ReplicationHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ConcurrentDatabaseEngine engine;

    ReplicationHandler(final ConcurrentDatabaseEngine engine) {
        this.engine = engine;
    }

    @Override
    public void handle(final HttpExchange exchange) throws IOException {
        final String path = exchange.getRequestURI().getPath();
        if (!ReplicationProtocol.CHECK.equals(path) && !ReplicationProtocol.COPY.equals(path)) {
            HttpResponses.send(exchange, 404, refusal("Not found"));
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            HttpResponses.methodNotAllowed(exchange);
            return;
        }
        if (engine.requiresSignIn() && !admitted(exchange)) {
            return;
        }
        final JsonNode asked;
        try {
            asked = MAPPER.readTree(HttpResponses.readBody(exchange));
        } catch (final JacksonException malformed) {
            HttpResponses.send(exchange, 400, refusal("The request is not JSON."));
            return;
        }
        final String account = text(asked, ReplicationProtocol.ACCOUNT);
        final String database = text(asked, ReplicationProtocol.DATABASE);
        if (account == null || account.isEmpty() || database == null) {
            HttpResponses.send(exchange, 400, refusal("The request names no account or no database."));
            return;
        }
        final AccountIdentity asking = new AccountIdentity(text(asked, ReplicationProtocol.ASKING_ORGANIZATION),
            text(asked, ReplicationProtocol.ASKING_ACCOUNT), text(asked, ReplicationProtocol.ASKING_LOCATOR), null);
        final DatabaseCopy copy;
        try {
            final InProcessReplicationPeer own = new InProcessReplicationPeer(engine.getEngine());
            if (!AccountName.parse(account).names(own.identity())) {
                throw ReplicationRefusals.anotherAccount(AccountName.parse(account), AccountName.of(own.identity()));
            }
            if (ReplicationProtocol.CHECK.equals(path)) {
                own.requirePrimary(database, asking);
                copy = null;
            } else {
                copy = own.copyOf(database, asking, null);
            }
        } catch (final RuntimeException refused) {
            HttpResponses.send(exchange, ReplicationProtocol.REFUSED, refusal(String.valueOf(refused.getMessage())));
            return;
        }
        if (copy == null) {
            HttpResponses.send(exchange, 200, "{}");
            return;
        }
        final String state = copy.drawState();
        exchange.getResponseHeaders().set(ReplicationProtocol.STATE_HEADER, state);
        // Marks of another run of this engine say nothing of its tables now.
        final boolean sameRun = copy.sourceRun().equals(text(asked, ReplicationProtocol.HELD_RUN));
        if (sameRun && state.equals(text(asked, ReplicationProtocol.HELD_STATE))) {
            exchange.sendResponseHeaders(HttpURLConnection.HTTP_NO_CONTENT, -1);
            exchange.close();
            logger.debug("Database {} stands as account {} holds it", copy.sourceDatabase(),
                AccountName.of(asking).spelled());
            return;
        }
        final Set<Long> held = new HashSet<Long>();
        if (sameRun) {
            for (final JsonNode mark : asked.path(ReplicationProtocol.HELD_MARKS)) {
                held.add(Long.valueOf(mark.asLong()));
            }
        }
        send(exchange, copy, asking, held);
    }

    /** Writes a copy as it is read off its rows: it is never held a second time. */
    private static void send(final HttpExchange exchange, final DatabaseCopy copy, final AccountIdentity asking,
                             final Set<Long> held) throws IOException {
        final String takes = exchange.getRequestHeaders().getFirst("Accept-Encoding");
        final boolean packed = takes != null && takes.toLowerCase(Locale.ROOT).contains("gzip");
        exchange.getResponseHeaders().set("Content-Type", ReplicationProtocol.COPY_TYPE);
        if (packed) {
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
        }
        final long from = System.nanoTime();
        exchange.sendResponseHeaders(200, 0);
        // Closed only once all of it is written: one that breaks off ends the connection without the end of the
        // answer, and the account that reads it takes nothing of it.
        final OutputStream out = exchange.getResponseBody();
        if (packed) {
            final GZIPOutputStream packing = new QuickGzipStream(out);
            copy.writeTo(packing, held);
            packing.finish();
        } else {
            copy.writeTo(out, held);
        }
        out.close();
        long rows = 0;
        int tables = 0;
        for (final CopiedTable table : copy.tables()) {
            if (!held.contains(Long.valueOf(table.writeMark()))) {
                rows += table.rows().size();
                tables++;
            }
        }
        logger.info("Database {} replicated to account {}: {} rows of {} tables, {} tables unchanged, in {} ms",
            copy.sourceDatabase(), AccountName.of(asking).spelled(), rows, tables, copy.tables().size() - tables,
            (System.nanoTime() - from) / 1_000_000L);
    }

    /** Whether the request signs in as an administrator of the account; one that does not is answered here. */
    private boolean admitted(final HttpExchange exchange) throws IOException {
        final SessionContext session = SessionAdmission.open(engine,
            exchange.getRequestHeaders().getFirst("Authorization"), null);
        if (session == null) {
            HttpResponses.unauthorized(exchange);
            return false;
        }
        try {
            engine.executeQuery("USE ROLE ACCOUNTADMIN", session);
            return true;
        } catch (final RuntimeException refused) {
            logger.debug("Replication refused: {}", refused.getMessage());
        } finally {
            engine.removeSession(session.getSessionId());
        }
        HttpResponses.send(exchange, 403, refusal("The user is not granted the role ACCOUNTADMIN, which replication"
            + " asks for."));
        return false;
    }

    private static String text(final JsonNode asked, final String name) {
        final JsonNode value = asked.path(name);
        return value.isString() ? value.asString() : null;
    }

    private static String refusal(final String sentence) {
        return MAPPER.createObjectNode().put("success", false).put(ReplicationProtocol.MESSAGE, sentence).toString();
    }
}
