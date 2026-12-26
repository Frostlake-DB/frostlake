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

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.SqlScriptSplitter;
import dev.frostlake.functions.scalar.file.BuildStageFileUrl;
import dev.frostlake.functions.scalar.file.PresignedUrls;
import dev.frostlake.http.rest.RestApiHandler;
import dev.frostlake.http.rest.RestResults;
import dev.frostlake.http.streaming.StreamingIngestHandler;
import dev.frostlake.persistence.DataDirectory;
import dev.frostlake.persistence.DataDirectoryException;
import dev.frostlake.persistence.RestoredData;
import dev.frostlake.replication.ReplicationProtocol;
import java.io.File;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * HTTP server for Frostlake SQL Engine
 * Provides REST API for SQL execution with concurrent multi-user support.
 *
 * <p>The server listens on {@code http.port}; port 0 takes a free port, which {@link #getPort} reports once the
 * server is created. It runs an engine of its own, or serves one that already runs in the JVM - the engine of
 * {@code jdbc:frostlake:direct:<name>} connections - so its clients and those connections share one database.
 */
public class DatabaseHttpServer {
    private static final Logger logger = LoggerFactory.getLogger(DatabaseHttpServer.class);

    private final HttpServer server;
    private final ConcurrentDatabaseEngine engine;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String NO_DELAY_PROPERTY = "sun.net.httpserver.nodelay";
    /** The longest a stop waits for the requests in flight to be answered. */
    private static final long STOP_GRACE_MILLIS = 3000;
    private final int port;
    private final EngineConfig config;
    private final RestResults restResults;
    private final SnowflakeProtocolHandler snowflake;
    /** The Snowpipe Streaming endpoints; one handler serves both listeners, so both see the same channels. */
    private final StreamingIngestHandler streaming;
    /** The files moving between Snowflake's driver and the stages. */
    private final StageTransfers transfers;
    /** The HTTPS listener, or null where http.tls.port names none. */
    private final HttpsServer tlsServer;
    /** The threads that serve requests, the HTTPS listener's included, shut down when the server stops. */
    private final List<ExecutorService> executors = new ArrayList<>();
    /** The requests the listeners are answering, which a stop lets finish. */
    private final InFlightRequests inFlight = new InFlightRequests();
    /** The group the listeners' own threads run in, which tells the server when one of them ends of an Error. */
    private final ListenerThreads listeners;
    /** Whether the listeners have been closed: by a stop, or because one of them could no longer accept. */
    private final AtomicBoolean listenersClosed = new AtomicBoolean();
    /** What ended a listener, or null while none has ended so. */
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    /** Whether the application has asked the server to stop, after which nothing is told of a listener ending. */
    private volatile boolean stopRequested;
    /** What the application does about a server that can no longer serve, or null for nothing more. */
    private volatile ServerFailureHandler failureHandler;

    public DatabaseHttpServer(final int port) throws IOException {
        this(createConfigWithPort(port));
    }

    private static EngineConfig createConfigWithPort(final int port) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));
        return config;
    }

    public DatabaseHttpServer(final EngineConfig config) throws IOException {
        // The engine runs on the server's own configuration, so a file named on the command line sets the engine's
        // properties (database.default, http.session.idleTimeoutMinutes, ...) as well as the server's.
        this(config, engineFor(config));
    }

    /** An engine of the server's own, on the data directory the configuration names where it names one. */
    private static ConcurrentDatabaseEngine engineFor(final EngineConfig config) {
        DataDirectory.requireOwn(config);
        return new ConcurrentDatabaseEngine(config);
    }

    /**
     * A server over an engine that already runs in this JVM, such as the one {@code jdbc:frostlake:direct:<name>}
     * connections share (see {@code DatabaseDriver.directEngine}): the server's clients and the engine's other
     * clients read and write one database, each session its own. The configuration sets the server - its port, host
     * and listeners - and the engine keeps its own. Every request runs alone on the engine, as a direct connection's
     * statement does (see {@link ConcurrentDatabaseEngine#sharing}), and stopping the server ends its sessions and
     * leaves the engine running.
     *
     * @param config the server's configuration
     * @param engine the engine to serve
     * @throws IOException where a listener cannot be opened
     */
    public DatabaseHttpServer(final EngineConfig config, final DatabaseEngine engine) throws IOException {
        this(config, ConcurrentDatabaseEngine.sharing(engine));
    }

    private DatabaseHttpServer(final EngineConfig config, final ConcurrentDatabaseEngine engine) throws IOException {
        this.config = config;
        this.engine = engine;
        enableNoDelay();

        final String host = config.getHttpHost();
        this.server = listen(config, engine);
        // Port 0 takes a free port: the port bound is the one the server is reached at.
        this.port = server.getAddress().getPort();
        this.listeners = new ListenerThreads(this, port);

        // Set up handlers. Each is wrapped, so a fault its own handling does not answer is still answered
        // instead of leaving the client to time out.
        // Every request passes the guard first: the host it names, the origin it comes from, and for the SQL
        // endpoints the kind of body it carries (see RequestGuard).
        this.restResults = new RestResults(config.getRestSyncWaitMs(), config.getRestResultRetentionMs());
        // The Snowflake JDBC driver's own endpoints, so that driver connects here unchanged; one handler serves both
        // listeners, so a query run over one is followed by its ID over the other.
        this.transfers = new StageTransfers(engine);
        this.snowflake = new SnowflakeProtocolHandler(engine, config.getMaxRequestBytes(), transfers);
        this.streaming = new StreamingIngestHandler(engine);
        registerContexts(server, host, config);
        // The engine names this server in the presigned and file URLs it hands out.
        engine.getEngine().getConfig().setProperty(EngineConfig.PROP_HTTP_HOST, host);
        engine.getEngine().getConfig().setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));

        // Use a thread pool for handling requests
        final int maxConnections = config.getMaxConnections();
        server.setExecutor(pool("frostlake-http-" + port, maxConnections));

        // An HTTPS listener beside the plain one, where http.tls.port names one: the same endpoints, for a client
        // that speaks TLS only - the Snowflake driver's default.
        boolean whole = false;
        try {
            this.tlsServer = config.getHttpTlsPort() >= 0 ? tlsListener(host, maxConnections) : null;
            whole = true;
        } finally {
            if (!whole) {
                // Nobody is given the server, so nobody would let its port and its engine's data directory go.
                server.stop(0);
                engine.shutdown();
            }
        }

        logger.info("HTTP server created on {}:{} with max {} connections", host, port, maxConnections);
    }

    /** The HTTPS listener, with every endpoint. */
    private HttpsServer tlsListener(final String host, final int maxConnections) throws IOException {
        final HttpsConfigurator keys = new HttpsConfigurator(sslContext(config));
        final HttpsServer https = HttpsServer.create(new InetSocketAddress(host, config.getHttpTlsPort()), 0);
        https.setHttpsConfigurator(keys);
        registerContexts(https, host, config);
        https.setExecutor(pool("frostlake-https-" + https.getAddress().getPort(), maxConnections));
        return https;
    }

    /** Takes the server's port; where it cannot be had the engine, which nobody will be given, is shut down. */
    private static HttpServer listen(final EngineConfig config, final ConcurrentDatabaseEngine engine)
            throws IOException {
        boolean taken = false;
        try {
            final HttpServer listener = HttpServer.create(
                new InetSocketAddress(config.getHttpHost(), config.getHttpPort()), 0);
            taken = true;
            return listener;
        } finally {
            if (!taken) {
                engine.shutdown();
            }
        }
    }

    /**
     * A pool of request threads named after their listener - {@code frostlake-http-<port>-<n>} - kept so that stopping
     * the server ends them. A listener makes them from its own thread; they are put beside the listeners' group, not
     * in it, so a request thread that an Error ends is not taken for a listener that did (see ListenerThreads).
     */
    private ExecutorService pool(final String name, final int threads) {
        final AtomicInteger made = new AtomicInteger();
        final ExecutorService pool = Executors.newFixedThreadPool(threads, new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable work) {
                return new Thread(listeners.getParent(), work, name + "-" + made.incrementAndGet());
            }
        });
        executors.add(pool);
        return pool;
    }

    /**
     * Registers every endpoint on a listener. Each handler is wrapped, so a fault its own handling does not answer is
     * still answered instead of leaving the client to time out, and every request passes the guard first: the host it
     * names, the origin it comes from, and for the SQL endpoints the kind of body it carries (see RequestGuard). Each
     * request is counted while it runs, which a stop waits for.
     */
    private void registerContexts(final HttpServer target, final String host, final EngineConfig config) {
        final RequestGuard guard = new RequestGuard(target.getAddress().getAddress(), host,
            config.getCorsAllowedOrigins(), config.isHttpUiEnabled());
        target.createContext("/api/execute", counted(new ExecuteSqlHandler(engine), guard, true));
        target.createContext("/api/health", counted(new HealthCheckHandler(engine), guard, false));
        target.createContext("/api/sessions", counted(new SessionInfoHandler(engine), guard, true));
        target.createContext(ReplicationProtocol.CONTEXT, counted(new ReplicationHandler(engine), guard, true));
        target.createContext(RestApiHandler.CONTEXT, counted(new RestApiHandler(engine, restResults), guard, false));
        target.createContext(PresignedUrls.CONTEXT, counted(new PresignedFileHandler(), guard, false));
        target.createContext(BuildStageFileUrl.CONTEXT, counted(new StageFileUrlHandler(engine), guard, false));
        for (final String context : SnowflakeProtocolHandler.CONTEXTS) {
            target.createContext(context, counted(snowflake, guard, true));
        }
        target.createContext(StreamingIngestHandler.CONTEXT, counted(streaming, guard, false));
        target.createContext(StreamingIngestHandler.TOKEN_CONTEXT, counted(streaming, guard, false));
        target.createContext(StreamingIngestHandler.TELEMETRY_CONTEXT, counted(streaming, guard, false));
        target.createContext(StreamingIngestHandler.FILES_CONTEXT, counted(streaming, guard, false));
        // A staged file may be larger than the largest request; only a transfer the server opened is received at all.
        target.createContext(StageObjectHandler.CONTEXT, new CountedHandler(
            new ErrorAnsweringHandler(new StageObjectHandler(transfers), guard, false, 0L), inFlight));
        if (config.isHttpUiEnabled()) {
            target.createContext(WorkbenchHandler.CONTEXT, counted(new WorkbenchHandler(), guard, false));
        }
    }

    /** Where the files on their way to and from the stages are kept, or null before the first. */
    Path transferDirectory() {
        return transfers.directory();
    }

    /** A handler wrapped to answer its faults and pass the guard (see ErrorAnsweringHandler), and counted. */
    private HttpHandler counted(final HttpHandler handler, final RequestGuard guard, final boolean jsonBody) {
        return new CountedHandler(new ErrorAnsweringHandler(handler, guard, jsonBody, config.getMaxRequestBytes()),
            inFlight);
    }

    /** The HTTPS listener's TLS context, from the keystore http.tls.keystore names. */
    private static SSLContext sslContext(final EngineConfig config) throws IOException {
        final String keystore = config.getHttpTlsKeystore();
        if (keystore.isEmpty()) {
            throw new IOException(EngineConfig.PROP_HTTP_TLS_PORT + " needs " + EngineConfig.PROP_HTTP_TLS_KEYSTORE
                + ", the keystore holding the server's key and certificate");
        }
        final char[] password = config.getHttpTlsKeystorePassword().toCharArray();
        try (InputStream in = Files.newInputStream(Paths.get(keystore))) {
            final KeyStore store = KeyStore.getInstance(config.getHttpTlsKeystoreType());
            store.load(in, password);
            final KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password);
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);
            return context;
        } catch (final GeneralSecurityException unreadable) {
            throw new IOException("The keystore " + keystore + " cannot be read: " + unreadable.getMessage(),
                unreadable);
        }
    }

    /**
     * Start the HTTP server
     */
    public void start() {
        listeners.start(server);
        logger.info("Frostlake HTTP server started on port {}", port);
        if (tlsServer != null) {
            listeners.start(tlsServer);
            logger.info("Frostlake HTTPS listener started on port {}", getTlsPort());
        }
        logger.info("API endpoints:");
        logger.info("  POST /api/execute - Execute SQL");
        logger.info("  GET  /api/health - Health check");
        logger.info("  POST /session/v1/login-request, /queries/v1/query-request - Snowflake JDBC driver");
        logger.info("  GET  /api/sessions - Session information");
        logger.info("  POST /api/sessions - Start a session");
        logger.info("  DELETE /api/sessions/{id} - Release a session");
        logger.info("  /api/v2/... - Snowflake REST APIs for resource management");
        logger.info("  /v2/streaming/... - Snowpipe Streaming (high-performance) REST API");
    }

    /**
     * TCP no-delay for every socket the server accepts. The JDK server leaves Nagle's algorithm on and
     * writes a response's headers and body as two segments, so on a kept-alive connection the body waits
     * for the client's delayed ACK — about 40 ms per statement on Linux and macOS. The JDK reads the
     * property once, when its server configuration first loads, so it is set before the first server is
     * created; a value the launcher chose is left alone.
     */
    private static void enableNoDelay() {
        if (System.getProperty(NO_DELAY_PROPERTY) == null) {
            System.setProperty(NO_DELAY_PROPERTY, "true");
        }
    }

    /**
     * Stop the HTTP server: the requests in flight are answered first, for at most three seconds, and the listeners
     * then stop at once, so a server with none open stops without waiting.
     */
    public void stop() {
        logger.info("Stopping Frostlake HTTP server");
        stopRequested = true;
        inFlight.awaitNone(STOP_GRACE_MILLIS);
        closeListeners();
        listeners.release();
        transfers.close();
        // A listener's stop leaves the threads it was given; ended here, they no longer keep the JVM alive.
        for (final ExecutorService pool : executors) {
            pool.shutdown();
        }
        restResults.shutdown();
        engine.shutdown();
        logger.info("Frostlake HTTP server stopped");
    }

    /** Closes the listeners' ports and connections, once: a stop does, and so does a listener that ended. */
    private void closeListeners() {
        if (!listenersClosed.compareAndSet(false, true)) {
            return;
        }
        try {
            server.stop(0);
        } finally {
            if (tlsServer != null) {
                tlsServer.stop(0);
            }
        }
    }

    /**
     * Told, on that thread, that a listener's own thread ended of something it did not catch - an Error, an exhausted
     * heap most likely. The listener's port would stay open with nothing left to accept on it, and every client would
     * wait for an answer that never comes; so the server closes its ports, and a client is refused at once. What
     * follows is the application's to say (see {@link #setFailureHandler}): the standalone server ends its process,
     * and a server inside an application stays stopped, its engine untouched, until the application stops it.
     *
     * @param thread the thread that ended
     * @param cause  what ended it
     */
    void listenerEnded(final Thread thread, final Throwable cause) {
        // A server that is being stopped is not one that failed, and the application is told of one failure only.
        final boolean failed = !stopRequested && failure.compareAndSet(null, cause);
        try {
            logger.error("The listener thread {} of the HTTP server on port {} ended: the server can accept no"
                + " request any more and closes its ports", thread.getName(), port, cause);
        } catch (final RuntimeException | Error ignored) {
            // Logging takes memory, which may be what ran out: the ports are closed all the same.
        }
        try {
            closeListeners();
            letGoOfThePort(thread);
        } catch (final RuntimeException | Error ignored) {
            // Closing takes memory too; the application is told all the same, and may end the process.
        } finally {
            final ServerFailureHandler handler = failureHandler;
            if (failed && handler != null) {
                handler.serverFailed(this, cause);
            }
        }
    }

    /**
     * Lets a listener's ended thread leave the way it leaves a stop. The JDK listener's port is its own thread's to
     * let go of: that thread closes the selector the port is registered with as its loop ends, and the Error took it
     * past that, which is what leaves the port open with nothing accepting on it. Its loop is entered once more, on
     * the thread itself and with the listener stopped by now, so it ends at once: it closes the selector, and with it
     * the port.
     *
     * @param thread the listener's thread, which is the one running this
     */
    private static void letGoOfThePort(final Thread thread) {
        if (thread == Thread.currentThread()) {
            thread.run();
        }
    }

    /**
     * What ended a listener of this server, after which it closed its ports and serves no more; null while the server
     * serves, and after a stop its application asked for.
     *
     * @return the Error, or null
     */
    public Throwable getFailure() {
        return failure.get();
    }

    /**
     * Sets what the application does about a server that can no longer serve because a listener ended of an Error. The
     * server closes its ports itself; the handler is called after that, once. Without one the server does nothing
     * more: it never ends the process it runs in unless the application says so (see {@link ExitOnServerFailure}).
     *
     * @param handler the handler, or null for none
     */
    public void setFailureHandler(final ServerFailureHandler handler) {
        this.failureHandler = handler;
    }

    public ConcurrentDatabaseEngine getEngine() {
        return engine;
    }

    /**
     * The port the server listens on: the one {@code http.port} names, or the free port it took for port 0.
     *
     * @return the port
     */
    public int getPort() {
        return port;
    }

    /**
     * The port the HTTPS listener took, or -1 where the server has none.
     *
     * @return the port
     */
    public int getTlsPort() {
        return tlsServer == null ? -1 : tlsServer.getAddress().getPort();
    }

    /**
     * Execute an init SQL file statement by statement. The split comes from the engine's own
     * grammar ({@link SqlScriptSplitter}) — the previous character-level $$-parity/trailing-';'
     * scan mis-grouped everything after {@code SELECT '$$';} and cut multi-line literals. Each
     * statement still executes independently so USE DATABASE / USE SCHEMA changes are visible to
     * subsequent statements and one failure does not stop the file.
     */
    private static void executeInitFile(final DatabaseHttpServer server,
                                        final SessionContext initSession,
                                        final String filePath) throws Exception {
        final String script = Files.readString(Path.of(filePath));
        for (final String stmt : SqlScriptSplitter.split(script)) {
            try {
                server.getEngine().execute(stmt, initSession);
            } catch (final Exception e) {
                logger.warn("Init file statement failed (continuing): {} — {}",
                    stmt.length() > 60 ? stmt.substring(0, 60) + "..." : stmt, e.getMessage());
            }
        }
    }

    /**
     * Main method to start the server
     */
    public static void main(final String[] args) {
        try {
            // Parse arguments: [port] [configFile] [--data <dir>] [-f|--file <sqlFile>]
            final ServerArguments arguments;
            try {
                arguments = ServerArguments.parse(args);
            } catch (final IllegalArgumentException malformed) {
                System.err.println("Error: " + malformed.getMessage());
                System.exit(1);
                return;
            }
            final EngineConfig config = arguments.config();
            final String initFile = arguments.initFile();

            final DatabaseHttpServer server = new DatabaseHttpServer(config);
            tellWhatWasRestored(server.getEngine().getEngine().getRestoredData());
            // A server of its own process ends the process when it can no longer serve, so that what started it
            // sees it gone instead of a port that answers nothing.
            server.setFailureHandler(new ExitOnServerFailure());

            // Execute init file before starting to accept requests
            if (initFile != null) {
                final File f = new File(initFile);
                if (!f.exists()) {
                    System.err.println("Error: init file not found: " + initFile);
                    System.exit(1);
                }
                logger.info("Executing init file: {}", initFile);
                final SessionContext initSession = server.getEngine().getOrCreateSession("init");
                executeInitFile(server, initSession, initFile);
                logger.info("Init file executed successfully: {}", initFile);
            }

            server.start();

            // Add shutdown hook
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    logger.info("Shutdown hook triggered");
                    server.stop();
                }
            }));

            logger.info("Server is running. Press Ctrl+C to stop.");

        } catch (final DataDirectoryException refused) {
            logger.error("Failed to start server: {}", refused.getMessage());
            System.err.println("Error: " + refused.getMessage());
            System.exit(1);
        } catch (final Exception e) {
            logger.error("Failed to start server", e);
            System.err.println("Error: the server did not start: " + e.getMessage());
            System.exit(1);
        }
    }

    /**
     * Tells whoever started the server where its data is and what was restored: the log may go to a file, and a
     * server that keeps its data must not look like one that lost it.
     */
    private static void tellWhatWasRestored(final RestoredData restored) {
        if (restored == null) {
            return;
        }
        System.out.println(restored.summary());
        if (restored.warning() != null) {
            System.err.println("Warning: " + restored.warning());
        }
    }
}
