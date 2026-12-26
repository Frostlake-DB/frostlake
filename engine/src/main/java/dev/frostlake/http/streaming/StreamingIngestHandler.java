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

package dev.frostlake.http.streaming;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.AwsChunkedStream;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import io.airlift.compress.zstd.ZstdInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * The REST API of Snowpipe Streaming's high-performance architecture, so that a streaming client writes rows into a
 * table of the engine (see {@code docs/snowpipe-streaming.md}): the ingest host's name, the exchange of a scoped
 * token, and on a pipe's channels the open, the append of an NDJSON batch, the status and the drop. A table is
 * written through its default pipe {@code <TABLE>-STREAMING}, which no pipe object stands for, or through a pipe
 * created over {@code TABLE(DATA_SOURCE(TYPE => 'STREAMING'))}, whose projection is applied to each row.
 *
 * <p>Each request runs its statements in a session of its own, opened for the request and ended with it. A channel
 * outlives its requests and may be written by many clients in turn, each under its own token and role, so no
 * session could be the channel's; and a session a request left behind would hold nothing a later one needs, while
 * it could expire between two batches. A batch is one INSERT in that session, committed as it ends.
 *
 * <p>A request waits for the engine once. It reads its rows for the pipe the request before found (see
 * {@link StreamingPipes}), holding nothing; the statement that loads them carries the request's entry (see
 * {@link StreamingEntry}), which lets the request in, looks the pipe up again as the request's role sees it and
 * places the session, all under what the statement holds; and a session that ran nothing but that ends without the
 * engine. Where the entry finds another pipe than the rows were read for, nothing has run, and the request reads
 * its rows again for the pipe found.
 *
 * <p>An error is answered as {@code {"code": ..., "message": ...}} with its HTTP status.
 */
public final class StreamingIngestHandler implements HttpHandler {

    /** The context path of the streaming endpoints. */
    public static final String CONTEXT = "/v2/streaming";
    /** The context path of the scoped-token exchange. */
    public static final String TOKEN_CONTEXT = "/oauth/token";

    /** The path a streaming SDK sends its own metrics to, which are taken and dropped. */
    public static final String TELEMETRY_CONTEXT = "/telemetry/send/sessionless";

    /** The path a streaming SDK writes the batches it sends as files to. */
    public static final String FILES_CONTEXT = StreamingFiles.CONTEXT;

    /** The largest batch an append takes, as it is sent: 4 MB (documented). */
    static final int MAX_APPEND_BYTES = 4 * 1024 * 1024;

    private static final Logger logger = LoggerFactory.getLogger(StreamingIngestHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BULK_STATUS = ":bulk-channel-status";
    private static final String PIPE_INFO = ":pipe-info";
    private static final String ROWS = "rows";
    private static final String FILE_BUFFER = "filebuffer";
    /** How many times a request reads its rows again for a pipe found changed before it loads them as it has them. */
    private static final int READ_AGAIN = 3;

    private final ConcurrentDatabaseEngine engine;
    private final StreamingAccess access;
    private final StreamingChannels channels;
    private final StreamingFiles files = new StreamingFiles();
    private final StreamingPipes pipes = new StreamingPipes();

    /**
     * @param engine the engine the rows are written to
     */
    public StreamingIngestHandler(final ConcurrentDatabaseEngine engine) {
        this.engine = engine;
        this.access = new StreamingAccess(engine);
        final EngineConfig config = engine.getEngine().getConfig();
        this.channels = new StreamingChannels(config.isWalEnabled()
            ? Paths.get(config.getPersistenceDirectory()) : null);
        engine.getEngine().getCatalog().setIngestChannels(channels);
    }

    @Override
    public void handle(final HttpExchange exchange) throws IOException {
        StreamingAnswer answer;
        try {
            answer = dispatch(exchange);
        } catch (final StreamingRefusal refused) {
            answer = StreamingAnswer.error(refused.status(), refused.code(), refused.getMessage());
        } catch (final StreamingStatementFailure failed) {
            answer = failed.isUnauthorized()
                ? StreamingAnswer.error(403, StreamingRefusal.NO_TABLE, failed.getMessage())
                : failed.state() != null
                    ? StreamingAnswer.error(400, "ERR_PIPE_STATEMENT_FAILED", failed.getMessage())
                    : StreamingAnswer.error(500, "ERR_INTERNAL_SERVER_ERROR", failed.getMessage());
            if (failed.state() == null) {
                logger.error("Streaming request failed: {} {}", exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(), failed);
            }
        }
        logger.debug("{} {} answered {}", exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
            Integer.valueOf(answer.status()));
        exchange.getResponseHeaders().set("Content-Type", answer.contentType());
        if (answer.entityTag() != null) {
            exchange.getResponseHeaders().set("ETag", '"' + answer.entityTag() + '"');
        }
        exchange.sendResponseHeaders(answer.status(), answer.body().length == 0 ? -1 : answer.body().length);
        if (answer.body().length > 0) {
            final OutputStream out = exchange.getResponseBody();
            out.write(answer.body());
            out.close();
        } else {
            exchange.close();
        }
    }

    private StreamingAnswer dispatch(final HttpExchange exchange) throws IOException {
        final String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
        final String path = exchange.getRequestURI().getRawPath();
        final String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        final Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        if (TOKEN_CONTEXT.equals(path)) {
            requireMethod(method, "POST");
            return exchangeToken(exchange, authorization);
        }
        if (path.startsWith(StreamingFiles.CONTEXT + "/")) {
            requireMethod(method, "PUT");
            return store(exchange, StreamingNames.decoded(path.substring(1)));
        }
        if (TELEMETRY_CONTEXT.equals(path)) {
            exchange.getRequestBody().readAllBytes();
            final ObjectNode taken = JsonNodeFactory.instance.objectNode();
            taken.putNull("code");
            taken.put("data", "Log Received");
            taken.putNull("message");
            taken.put("success", true);
            return StreamingAnswer.json(taken);
        }
        final String[] parts = path.length() > CONTEXT.length() + 1 && path.startsWith(CONTEXT + "/")
            ? path.substring(CONTEXT.length() + 1).split("/", -1) : new String[0];
        for (int i = 0; i < parts.length; i++) {
            parts[i] = StreamingNames.decoded(parts[i]);
        }
        if (parts.length == 1 && "hostname".equals(parts[0])) {
            requireMethod(method, "GET");
            exchange.getRequestBody().readAllBytes();
            access.admit(access.grantOf(authorization));
            return StreamingAnswer.text(hostName(exchange));
        }
        if (parts.length >= 6 && "databases".equals(parts[0]) && "schemas".equals(parts[2])
                && "pipes".equals(parts[4])) {
            final String database = StreamingNames.canonical(parts[1]);
            final String schema = StreamingNames.canonical(parts[3]);
            if (parts.length == 6 && parts[5].endsWith(BULK_STATUS)) {
                requireMethod(method, "POST");
                return status(exchange, authorization, database, schema, StreamingNames.canonicalPipe(
                    parts[5].substring(0, parts[5].length() - BULK_STATUS.length())));
            }
            if (parts.length == 6 && parts[5].endsWith(PIPE_INFO)) {
                return pipeInfo(exchange, authorization, database, schema, StreamingNames.canonicalPipe(
                    parts[5].substring(0, parts[5].length() - PIPE_INFO.length())));
            }
            if (parts.length == 8 && "channels".equals(parts[6])) {
                final String pipe = StreamingNames.canonicalPipe(parts[5]);
                final String channel = StreamingNames.canonical(parts[7]);
                if ("PUT".equals(method)) {
                    return open(exchange, authorization, database, schema, pipe, channel);
                }
                requireMethod(method, "DELETE");
                return drop(exchange, authorization, database, schema, pipe, channel);
            }
        }
        final String last = parts.length == 0 ? "" : parts[parts.length - 1];
        if (parts.length >= 7 && "data".equals(parts[0]) && "databases".equals(parts[1])
                && "schemas".equals(parts[3]) && (ROWS.equals(last) || FILE_BUFFER.equals(last))) {
            final String database = StreamingNames.canonical(parts[2]);
            final String schema = StreamingNames.canonical(parts[4]);
            if (parts.length == 8 && "tables".equals(parts[5])) {
                requireMethod(method, "POST");
                // A table's endpoint writes through the table's default pipe, on its channel that is never opened.
                return append(exchange, authorization, database, schema, StreamingNames.canonical(parts[6])
                    + StreamingNames.DEFAULT_PIPE_SUFFIX, StreamingNames.ELASTIC, query, FILE_BUFFER.equals(last));
            }
            if (parts.length == 10 && "pipes".equals(parts[5]) && "channels".equals(parts[7])) {
                requireMethod(method, "POST");
                return append(exchange, authorization, database, schema, StreamingNames.canonicalPipe(parts[6]),
                    StreamingNames.canonical(parts[8]), query, FILE_BUFFER.equals(last));
            }
        }
        exchange.getRequestBody().readAllBytes();
        logger.debug("No streaming endpoint at {} {}", method, path);
        throw new StreamingRefusal(404, "ERR_ENDPOINT_NOT_FOUND",
            "No Snowpipe Streaming endpoint at " + method + " " + path + ".");
    }

    private static void requireMethod(final String method, final String served) {
        if (!served.equals(method)) {
            throw new StreamingRefusal(405, "ERR_METHOD_NOT_ALLOWED",
                "The endpoint is served with " + served + ", not " + method + ".");
        }
    }

    /**
     * The name of the host a client reaches the streaming endpoints at: the one it reached this server at, without
     * the port. A host's name carries none, and the streaming SDK adds the port of the account URL it was given.
     */
    private static String hostName(final HttpExchange exchange) {
        final String host = exchange.getRequestHeaders().getFirst("Host");
        if (host == null || host.isBlank()) {
            return exchange.getLocalAddress().getHostString();
        }
        final String named = host.trim();
        final int port = named.lastIndexOf(':');
        return port > named.lastIndexOf(']') ? named.substring(0, port) : named;
    }

    /** A file an SDK writes as an object store's client does, to be named to a channel afterwards. */
    private StreamingAnswer store(final HttpExchange exchange, final String objectPath) throws IOException {
        final String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        final String hash = exchange.getRequestHeaders().getFirst("x-amz-content-sha256");
        final boolean chunked = encoding != null && encoding.contains("aws-chunked")
            || hash != null && hash.startsWith("STREAMING-");
        final byte[] content;
        try (InputStream body = chunked ? new AwsChunkedStream(exchange.getRequestBody())
                : exchange.getRequestBody()) {
            content = body.readAllBytes();
        }
        return StreamingAnswer.stored(files.store(objectPath, content));
    }

    private StreamingAnswer exchangeToken(final HttpExchange exchange, final String authorization)
            throws IOException {
        final Map<String, String> form = query(new String(exchange.getRequestBody().readAllBytes(),
            StandardCharsets.UTF_8));
        final String token = access.scopedToken(access.grantOf(authorization), form.get("scope"));
        return StreamingAnswer.text(token);
    }

    private StreamingAnswer open(final HttpExchange exchange, final String authorization, final String database,
                                 final String schema, final String pipeName, final String channelName)
            throws IOException {
        final JsonNode body = jsonBody(exchange);
        final JsonNode offset = body.get("offset_token");
        final String offsetToken = offset == null || offset.isNull() ? null : offset.asString();
        if (StreamingNames.ELASTIC.equals(channelName)) {
            throw StreamingRefusal.badRequest("ELASTIC names the channel every pipe has without its being opened.");
        }
        // The pipe's load runs for no row: what the engine refuses it for is refused here, before a row is sent.
        through(null, access.grantOf(authorization), database, schema, pipeName, null);
        while (true) {
            final StreamingChannel channel = channels.obtain(database, schema, pipeName, channelName);
            synchronized (channel) {
                if (channel.isDropped()) {
                    continue;
                }
                if (isOfAnotherTable(channel)) {
                    // The table of the channel was dropped, and the channel with it: one of the name starts anew.
                    channels.drop(channel);
                    continue;
                }
                final ObjectNode answer = JsonNodeFactory.instance.objectNode();
                answer.put("next_continuation_token", channel.open(offsetToken));
                answer.set("channel_status", channel.status());
                channels.changed(channel);
                return StreamingAnswer.json(answer);
            }
        }
    }

    /**
     * Loads a batch through its pipe, or runs the pipe's load for no row, the request waiting for the engine once:
     * the rows are read for the pipe a request last found, and the statement that loads them looks the pipe up
     * again under what it holds (see {@link StreamingEntry}). Where it finds another, the rows are read again for
     * that one. A pipe never found before is looked up first, sharing the engine.
     *
     * @param channel   the channel the batch is appended to, which is told where its pipe or table went; null for
     *                  a request that appends to none
     * @param grant     who the request runs as
     * @param database  the pipe's database, as the catalog spells it
     * @param schema    its schema
     * @param pipeName  the pipe
     * @param rows      the batch's rows, one JSON object a line; null to run the load for no row
     * @return what became of the rows, or null where there were none to load
     */
    private StreamingLoadResult through(final StreamingChannel channel, final StreamingGrant grant,
                                        final String database, final String schema, final String pipeName,
                                        final byte[] rows) {
        final String key = StreamingPipes.key(database, schema, pipeName);
        StreamingPipe pipe = pipes.expected(key);
        if (pipe == null) {
            pipe = found(channel, grant, database, schema, pipeName);
        }
        for (int again = 0; ; again++) {
            final SessionContext session = access.begin();
            // A pipe that keeps changing under the request is loaded through as it was last found, as a request
            // that looked it up before its load would.
            final StreamingEntry entry = new StreamingEntry(access, grant, database, schema, pipeName,
                again < READ_AGAIN ? pipe : null, true);
            final StreamingSql sql = new StreamingSql(engine, session, entry);
            try {
                final StreamingLoadResult loaded;
                try {
                    if (rows == null) {
                        sql.load(pipe.probe(), Collections.<StreamingRow>emptyList());
                        loaded = null;
                    } else {
                        loaded = new StreamingLoader(sql, pipe).load(rows);
                    }
                } catch (final StreamingRefusal refused) {
                    // A request refused before any statement of it ran has not looked its pipe up: a pipe that
                    // is not there is the first thing it is told.
                    sql.enter();
                    throw refused;
                }
                // So has one none of whose rows could be read.
                sql.enter();
                pipes.keep(key, pipe);
                return loaded;
            } catch (final StreamingPipeMoved moved) {
                pipe = moved.found();
                pipes.keep(key, pipe);
            } catch (final StreamingRefusal refused) {
                if (entry.isPipeRefused()) {
                    told(channel, key, refused);
                }
                throw refused;
            } finally {
                engine.endSession(session);
            }
        }
    }

    /**
     * Lets in a request that loads nothing, as its load would have let it in: its user and its role are judged,
     * and for the channel that is never opened its pipe is looked up, which is what that channel is there by.
     */
    private void letIn(final StreamingGrant grant, final boolean elastic, final String database,
                       final String schema, final String pipeName) {
        if (elastic) {
            found(null, grant, database, schema, pipeName);
        } else {
            engine.endSession(access.open(grant));
        }
    }

    /**
     * Looks a pipe up for a request, sharing the engine, where no request found it before.
     *
     * @param channel  the channel to tell where the pipe or its table is not there, or null
     * @param grant    who the request runs as
     * @param database the pipe's database
     * @param schema   its schema
     * @param pipeName the pipe
     * @return the pipe
     * @throws StreamingRefusal where the user or the role is refused, or the pipe is not there for the role
     */
    private StreamingPipe found(final StreamingChannel channel, final StreamingGrant grant, final String database,
                                final String schema, final String pipeName) {
        final String key = StreamingPipes.key(database, schema, pipeName);
        final SessionContext session = access.begin();
        final StreamingEntry entry = new StreamingEntry(access, grant, database, schema, pipeName, null, false);
        try {
            engine.prepare(session, entry);
            entry.settle();
        } catch (final StreamingRefusal refused) {
            if (entry.isPipeRefused()) {
                told(channel, key, refused);
            }
            throw refused;
        } finally {
            engine.endSession(session);
        }
        pipes.keep(key, entry.found());
        return entry.found();
    }

    /**
     * The pipe or its table went since the channel was opened: the channel says so until it is opened again
     * (documented status codes), and the pipe is looked up anew by the next request.
     */
    private void told(final StreamingChannel channel, final String key, final StreamingRefusal gone) {
        pipes.forget(key);
        if (channel != null) {
            channel.invalidate(gone.code());
            channels.changed(channel);
        }
    }

    private StreamingAnswer append(final HttpExchange exchange, final String authorization, final String database,
                                   final String schema, final String pipeName, final String channelName,
                                   final Map<String, String> query, final boolean fileBuffer)
            throws IOException {
        final boolean elastic = StreamingNames.ELASTIC.equals(channelName);
        final byte[] sent = exchange.getRequestBody().readAllBytes();
        final String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        final String token = query.get("continuationToken");
        final String offsetToken;
        final JsonNode fragments;
        if (fileBuffer) {
            // The batch was written as files: the body names their pieces, each with the offset token it ends at.
            fragments = fileFragments(decoded(sent, encoding));
            String ends = null;
            for (final JsonNode fragment : fragments) {
                final JsonNode end = fragment.get("fragment_end_offset_token");
                ends = end == null || end.isNull() ? ends : end.asString();
            }
            offsetToken = ends;
        } else {
            if (sent.length > MAX_APPEND_BYTES) {
                throw new StreamingRefusal(413, "ERR_PAYLOAD_TOO_LARGE",
                    "The request payload is larger than the 4 MB an append takes.");
            }
            fragments = null;
            offsetToken = query.get("endOffsetToken") != null ? query.get("endOffsetToken")
                : query.get("offsetToken");
        }
        if (elastic && (token != null || query.get("endOffsetToken") != null || query.get("offsetToken") != null
                || query.get("startOffsetToken") != null)) {
            throw StreamingRefusal.badRequest("A request to the ELASTIC channel carries no continuationToken,"
                + " offsetToken, startOffsetToken or endOffsetToken.");
        }
        if (!elastic && token == null) {
            throw StreamingRefusal.badRequest("The continuationToken query parameter is required.");
        }
        final String key = StreamingChannel.key(database, schema, pipeName, channelName);
        if (!elastic && channels.find(key) == null) {
            throw noChannel(database, schema, pipeName, channelName);
        }
        final StreamingGrant grant = access.grantOf(authorization);
        StreamingChannel channel = channels.find(key);
        if (elastic && channel == null) {
            // The channel that is never opened is there once its pipe is.
            found(null, grant, database, schema, pipeName);
            channel = channels.obtain(database, schema, pipeName, channelName);
        }
        if (channel == null) {
            throw noChannel(database, schema, pipeName, channelName);
        }
        synchronized (channel) {
            final long started = System.currentTimeMillis();
            final byte[] rows;
            try {
                if (channel.isDropped()) {
                    throw noChannel(database, schema, pipeName, channelName);
                }
                if (!elastic && channel.isRepeatOfLast(token, query.get("requestId"))) {
                    letIn(grant, false, database, schema, pipeName);
                    final ObjectNode again = JsonNodeFactory.instance.objectNode();
                    again.put("next_continuation_token", channel.continuationToken());
                    return StreamingAnswer.json(again);
                }
                // Read once the batch is known to be the channel's next: one sent again has its file loaded and
                // gone.
                rows = fragments == null ? decoded(sent, encoding) : fileRows(fragments);
            } catch (final StreamingRefusal early) {
                // A request that loads nothing is let in before it is told why: a user or a role that is refused
                // is refused first, as it is where the request's load lets it in.
                letIn(grant, elastic, database, schema, pipeName);
                throw early;
            }
            // The channel that is never opened is told nothing: it is there for as long as its pipe is.
            final StreamingLoadResult loaded = through(elastic ? null : channel, grant, database, schema, pipeName,
                rows);
            channel.committed(loaded, elastic ? null : offsetToken, System.currentTimeMillis() - started,
                query.get("requestId"));
            channels.changed(channel);
            if (fragments != null) {
                for (final JsonNode fragment : fragments) {
                    // A file one piece spans whole has been loaded whole.
                    if (fragment.path("fragment_start_byte_offset").asLong(0L) == 0L
                            && fragment.path("fragment_length_bytes").asLong(-1L)
                                == fragment.path("file_length_bytes").asLong(-2L)) {
                        files.loaded(fragment.path("file_path").asString(""));
                    }
                }
            }
            final ObjectNode answer = JsonNodeFactory.instance.objectNode();
            if (elastic) {
                answer.put("message", "OK");
            } else {
                answer.put("next_continuation_token", channel.continuationToken());
            }
            return StreamingAnswer.json(answer);
        }
    }

    /**
     * Whether a channel of a table's default pipe was opened before the table that now has the name was made: its own
     * was dropped or replaced since. A table brought back by an UNDROP or a rename is the one it was.
     */
    private boolean isOfAnotherTable(final StreamingChannel channel) {
        final String table = StreamingNames.defaultPipeTable(channel.pipe());
        final Database database = engine.getEngine().getCatalog().findDatabase(channel.database());
        if (table == null || database == null || !database.hasSchemaExact(channel.schema())) {
            return false;
        }
        final Schema schema = database.schemaExact(channel.schema());
        final Table standing = schema.hasPipeExact(channel.pipe()) ? null : schema.tableExact(table);
        return standing != null && standing.getCreatedTime().toEpochMilli() > channel.createdOnMs();
    }

    private StreamingAnswer status(final HttpExchange exchange, final String authorization, final String database,
                                   final String schema, final String pipeName) throws IOException {
        final JsonNode names = jsonBody(exchange).get("channel_names");
        access.admit(access.grantOf(authorization));
        if (names == null || !names.isArray()) {
            throw StreamingRefusal.badRequest("The body must hold channel_names, an array of channel names.");
        }
        final ObjectNode answer = JsonNodeFactory.instance.objectNode();
        final ObjectNode statuses = answer.putObject("channel_statuses");
        for (final JsonNode name : names) {
            final String asked = name.asString("");
            final StreamingChannel channel = channels.find(StreamingChannel.key(database, schema, pipeName,
                StreamingNames.canonical(asked)));
            if (channel != null) {
                synchronized (channel) {
                    if (!channel.isDropped()) {
                        statuses.set(asked, channel.status());
                    }
                }
            }
        }
        return StreamingAnswer.json(answer);
    }

    private StreamingAnswer drop(final HttpExchange exchange, final String authorization, final String database,
                                 final String schema, final String pipeName, final String channelName)
            throws IOException {
        jsonBody(exchange);
        access.admit(access.grantOf(authorization));
        if (StreamingNames.ELASTIC.equals(channelName)) {
            throw StreamingRefusal.badRequest("The ELASTIC channel is its pipe's and cannot be dropped.");
        }
        final StreamingChannel channel = channels.find(StreamingChannel.key(database, schema, pipeName,
            channelName));
        if (channel == null) {
            throw noChannel(database, schema, pipeName, channelName);
        }
        synchronized (channel) {
            if (channel.isDropped()) {
                throw noChannel(database, schema, pipeName, channelName);
            }
            final ObjectNode answer = JsonNodeFactory.instance.objectNode();
            answer.put("last_committed_offset_token", channel.lastCommittedOffsetToken());
            channels.drop(channel);
            return StreamingAnswer.json(answer);
        }
    }

    /**
     * What a streaming SDK asks of a pipe as its client starts, before any channel is opened. The API's
     * documentation does not describe the call; the answer is the one the SDK reads (see {@link
     * StreamingFiles}). It names the encoding a BINARY column's text is read in - BASE64 for a table's default pipe
     * and the account's BINARY_INPUT_FORMAT, HEX, for another (documented) - and where the SDK writes the batches it
     * sends as files, and the key it encrypts them with.
     */
    private StreamingAnswer pipeInfo(final HttpExchange exchange, final String authorization,
                                     final String database, final String schema, final String pipeName)
            throws IOException {
        exchange.getRequestBody().readAllBytes();
        final StreamingPipe pipe = found(null, access.grantOf(authorization), database, schema, pipeName);
        final String host = exchange.getRequestHeaders().getFirst("Host");
        return StreamingAnswer.json(files.pipeInfo(host == null || host.isBlank()
            ? exchange.getLocalAddress().getHostString() + ":" + exchange.getLocalAddress().getPort()
            : host.trim(), pipe.isNamed() ? "HEX" : "BASE64"));
    }

    /** The rows of the pieces a {@code /filebuffer} request names, one after the other. */
    private byte[] fileRows(final JsonNode fragments) {
        final ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (final JsonNode fragment : fragments) {
            final byte[] rows = files.rows(fragment);
            all.write(rows, 0, rows.length);
            all.write('\n');
        }
        return all.toByteArray();
    }

    /** The pieces of files a {@code /filebuffer} request names: a JSON array of at least one. */
    private static JsonNode fileFragments(final byte[] body) {
        try {
            final JsonNode fragments = MAPPER.readTree(body);
            if (!fragments.isArray() || fragments.isEmpty()) {
                throw StreamingRefusal.badRequest("The request body must be a non-empty array of file fragments.");
            }
            return fragments;
        } catch (final JacksonException malformed) {
            throw StreamingRefusal.badRequest("The request body is not valid JSON.");
        }
    }

    private static StreamingRefusal noChannel(final String database, final String schema, final String pipe,
                                              final String channel) {
        return new StreamingRefusal(404, StreamingRefusal.NO_CHANNEL, "Channel '" + channel + "' of pipe '"
            + database + "." + schema + "." + pipe + "' does not exist or not authorized.");
    }

    /** A request's JSON body, an empty object where it sends none. */
    private static JsonNode jsonBody(final HttpExchange exchange) throws IOException {
        final byte[] sent = decoded(exchange.getRequestBody().readAllBytes(),
            exchange.getRequestHeaders().getFirst("Content-Encoding"));
        if (sent.length == 0 || new String(sent, StandardCharsets.UTF_8).isBlank()) {
            return JsonNodeFactory.instance.objectNode();
        }
        try {
            final JsonNode body = MAPPER.readTree(sent);
            if (!body.isObject()) {
                throw StreamingRefusal.badRequest("The request body must be a JSON object.");
            }
            return body;
        } catch (final JacksonException malformed) {
            throw StreamingRefusal.badRequest("The request body is not valid JSON.");
        }
    }

    /** A body as it reads once its Content-Encoding is undone: gzip and zstd are read (documented), no other. */
    private static byte[] decoded(final byte[] sent, final String encoding) {
        final String named = encoding == null ? "" : encoding.trim().toLowerCase(Locale.ROOT);
        if (named.isEmpty() || "identity".equals(named)) {
            return sent;
        }
        if (!"gzip".equals(named) && !"zstd".equals(named)) {
            throw new StreamingRefusal(415, "ERR_UNSUPPORTED_CONTENT_ENCODING",
                "The Content-Encoding '" + encoding.trim() + "' is not supported; send gzip, zstd or no encoding.");
        }
        try (InputStream in = "gzip".equals(named) ? new GZIPInputStream(new ByteArrayInputStream(sent))
                : new ZstdInputStream(new ByteArrayInputStream(sent))) {
            return in.readAllBytes();
        } catch (final IOException | RuntimeException malformed) {
            throw StreamingRefusal.badRequest("The request body is not valid " + named + ": "
                + malformed.getMessage());
        }
    }

    private static Map<String, String> query(final String raw) {
        final Map<String, String> query = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return query;
        }
        for (final String pair : raw.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            final int equals = pair.indexOf('=');
            try {
                final String name = URLDecoder.decode(equals < 0 ? pair : pair.substring(0, equals),
                    StandardCharsets.UTF_8);
                final String value = equals < 0 ? "" : URLDecoder.decode(pair.substring(equals + 1),
                    StandardCharsets.UTF_8);
                if (!query.containsKey(name)) {
                    query.put(name, value);
                }
            } catch (final IllegalArgumentException malformed) {
                throw StreamingRefusal.badRequest("Malformed query string near '" + pair + "'.");
            }
        }
        return query;
    }
}
