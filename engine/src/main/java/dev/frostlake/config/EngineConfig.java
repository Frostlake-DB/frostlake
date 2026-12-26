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

package dev.frostlake.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Configuration manager for Frostlake SQL Engine
 * Loads configuration from frostlake.properties file
 */
public class EngineConfig {

    private static final Logger logger = LoggerFactory.getLogger(EngineConfig.class);

    private static final String DEFAULT_CONFIG_FILE = "frostlake.properties";
    private static final String USER_CONFIG_FILE = System.getProperty("user.home") + "/.frostlake/frostlake.properties";

    // Configuration property names (keys). Reference these constants instead of the raw string keys so the
    // property vocabulary lives in one place (defaults, getters, and external setProperty() callers agree).
    public static final String PROP_HTTP_PORT = "http.port";
    public static final String PROP_HTTP_HOST = "http.host";
    public static final String PROP_HTTP_MAX_CONNECTIONS = "http.maxConnections";
    public static final String PROP_HTTP_CORS_ALLOWED_ORIGINS = "http.cors.allowedOrigins";
    /** Whether the HTTP server serves the Workbench, its own browser page, under {@code /ui/}. */
    public static final String PROP_HTTP_UI_ENABLED = "http.ui.enabled";
    /** How long a {@code /api/v2} request waits for its operation before it is answered 202 Accepted. */
    public static final String PROP_HTTP_REST_SYNC_WAIT_MS = "http.rest.syncWaitMs";
    /** How long a {@code /api/v2} result handle stays fetchable after it was issued. */
    public static final String PROP_HTTP_REST_RESULT_RETENTION_MS = "http.rest.resultRetentionMs";
    /**
     * How long an HTTP session may sit idle before the server ends it, in minutes; 0 keeps every session until it
     * is released. The default is Snowflake's four hours (a session policy's SESSION_IDLE_TIMEOUT_MINS defaults to
     * 240), and a client that sets CLIENT_SESSION_KEEP_ALIVE sends heartbeats that count as activity.
     */
    public static final String PROP_HTTP_SESSION_IDLE_TIMEOUT_MINUTES = "http.session.idleTimeoutMinutes";
    /**
     * The most bytes a request body may hold, as sent and, for a compressed one, once unzipped; a larger one is
     * answered 413 before it is read whole. 0 or less sets no bound.
     */
    public static final String PROP_HTTP_MAX_REQUEST_BYTES = "http.maxRequestBytes";
    /**
     * How many requests' results the endpoint Snowflake's drivers use keeps for them to read by query id, the
     * oldest dropped first: a text of several statements counts once, with every statement's result. At least 1.
     */
    public static final String PROP_HTTP_SNOWFLAKE_KEPT_REQUESTS = "http.snowflake.keptRequests";
    /**
     * The port of the server's HTTPS listener, which serves every endpoint the plain one serves - what a Snowflake
     * driver connects to with its default {@code ssl=on}. None by default; it needs {@link #PROP_HTTP_TLS_KEYSTORE}.
     */
    public static final String PROP_HTTP_TLS_PORT = "http.tls.port";
    /** The keystore holding the HTTPS listener's key and certificate. */
    public static final String PROP_HTTP_TLS_KEYSTORE = "http.tls.keystore";
    /** The keystore's password, which is also its key's. */
    public static final String PROP_HTTP_TLS_KEYSTORE_PASSWORD = "http.tls.keystorePassword";
    /** The keystore's type: PKCS12 by default, JKS for an older one. */
    public static final String PROP_HTTP_TLS_KEYSTORE_TYPE = "http.tls.keystoreType";
    /**
     * Whether the HTTP server asks who a session is for: {@code none}, the default, starts every session as the
     * engine's own user and checks nothing; {@code password} starts a session only for a user of the catalog who
     * gives their password, and runs it as that user.
     */
    public static final String PROP_HTTP_AUTHENTICATION = "http.authentication";
    public static final String PROP_DATABASE_DEFAULT = "database.default";
    public static final String PROP_SCHEMA_DEFAULT = "schema.default";
    public static final String PROP_ACCOUNT_ID = "account.id";
    public static final String PROP_ACCOUNT_NAME = "account.name";
    public static final String PROP_ORGANIZATION_NAME = "organization.name";
    public static final String PROP_SNOWFLAKE_REGION = "snowflake.region";
    /**
     * Whether the engine makes itself findable to the other engines of its process as the account of its
     * organization and account name, for database replication: {@code true} unless set otherwise.
     */
    public static final String PROP_REPLICATION_REGISTER = "replication.register";
    /**
     * The prefix of the properties that place another account at a server: {@code replication.peer.<ORG>.<ACCOUNT>}
     * holds its URL, the names in upper case, and the same key with {@code .user} and {@code .password} who to log
     * in as.
     */
    public static final String PROP_REPLICATION_PEER_PREFIX = "replication.peer.";
    /**
     * What a replication statement does with an account the engine knows no peer for: {@code accept}, the default,
     * keeps what the statement declares; {@code refuse} answers that the account does not exist.
     */
    public static final String PROP_REPLICATION_UNKNOWN_ACCOUNTS = "replication.unknownAccounts";
    /**
     * How long, in milliseconds, a refresh that cannot let its own engine go waits for the primary's account to be
     * free, and the longest an account's server may stay silent while a copy is asked for and sent.
     */
    public static final String PROP_REPLICATION_COPY_WAIT_MILLIS = "replication.copyWaitMillis";
    /**
     * What the statement timeout of an interactive warehouse does: {@code enforce}, the default, cancels a statement
     * that outlives it where no fallback warehouse takes it over; {@code report} only shows it in SHOW PARAMETERS.
     */
    public static final String PROP_INTERACTIVE_STATEMENT_TIMEOUT = "interactiveWarehouse.statementTimeout";
    public static final String PROP_CONSTRAINTS_ENFORCE_PRIMARY_KEY = "constraints.enforce.primaryKey";
    public static final String PROP_CONSTRAINTS_ENFORCE_UNIQUE_KEY = "constraints.enforce.uniqueKey";
    public static final String PROP_CONSTRAINTS_ENFORCE_TYPES = "constraints.enforce.types";
    public static final String PROP_TIME_TRAVEL_ENABLED = "timeTravel.enabled";
    /** How many replaced row versions one table's time-travel window keeps before its oldest points go. */
    public static final String PROP_TIME_TRAVEL_MAX_RETAINED_ROWS = "timeTravel.maxRetainedRows";
    /** The row copies a table's time-travel window holds unless {@link #PROP_TIME_TRAVEL_MAX_RETAINED_ROWS} says. */
    public static final int DEFAULT_TIME_TRAVEL_MAX_RETAINED_ROWS = 1_000_000;
    public static final String PROP_EXECUTION_WINDOW_FRAME_VECTORS = "execution.window.frameVectors";
    public static final String PROP_TRANSACTION_DEFERRED_APPLY = "transaction.deferredApply";
    /**
     * Whether the sessions of a shared engine compute their DML statements beside each other, each taking the engine
     * alone only to apply what it computed; off, every statement that may write runs alone.
     */
    public static final String PROP_CONCURRENCY_PARALLEL_WRITES = "concurrency.parallelWrites";
    /**
     * Whether a dynamic table whose query allows it is refreshed by the change of its input; off, every refresh
     * that has something to read reads the table's whole query.
     */
    public static final String PROP_DYNAMIC_TABLES_DELTA_REFRESH = "dynamicTables.deltaRefresh";
    /**
     * Whether every refresh of a dynamic table computed from the change of its input is also computed from the
     * table's whole query, and fails where the two differ.
     */
    public static final String PROP_DYNAMIC_TABLES_VERIFY_DELTA = "dynamicTables.verifyDelta";
    /**
     * Whether a dynamic table's refresh by the change of its input is computed with the engine let go, which the
     * refresh then takes only to publish what it computed; off, a refresh holds the engine while it computes.
     */
    public static final String PROP_DYNAMIC_TABLES_REFRESH_BESIDE_REQUESTS = "dynamicTables.refreshBesideRequests";
    public static final String PROP_TRANSACTION_DEADLOCK_DETECTION_SECONDS = "transaction.deadlockDetectionSeconds";
    /** How long a wait that closes a deadlock lasts before its statement is refused, as an account takes. */
    public static final int DEFAULT_DEADLOCK_DETECTION_SECONDS = 300;
    public static final String PROP_COMMAND_REMOVE_ENABLED = "command.removeEnabled";
    public static final String PROP_DEFAULT_USER = "default.user";
    public static final String PROP_STORAGE_IN_MEMORY = "storage.inMemory";
    /**
     * Whether a clustering key does anything: on, the engine keeps each stored chunk's least and greatest value of a
     * key column and a scan filtered on the key skips the chunks that cannot match; off, CLUSTER BY is recorded and
     * nothing reads it.
     */
    public static final String PROP_STORAGE_CLUSTERING = "storage.clustering";
    /**
     * Whether a table and a dynamic table keep one object for the equal plain values the rows written to them hold
     * in a column (see {@link dev.frostlake.storage.SharedCells}). Answers are the same either way; off unless set.
     */
    public static final String PROP_STORAGE_SHARED_CELLS = "storage.sharedCells";
    /**
     * The directory a server or an engine keeps its data in: one setting for the write-ahead log, its checkpoints and
     * the internal stages (see {@link dev.frostlake.persistence.DataDirectory}). None by default, and the data ends
     * with the engine.
     */
    public static final String PROP_DATA_DIRECTORY = "data.directory";
    /**
     * Set by {@code jdbc:frostlake:file:<dir>?wal=false} beside {@link #PROP_DATA_DIRECTORY}: the directory is kept by
     * snapshots alone, without a log.
     */
    public static final String PROP_DATA_DIRECTORY_SNAPSHOTS_ONLY = "data.directory.snapshotsOnly";
    public static final String PROP_PERSISTENCE_ENABLED = "persistence.enabled";
    public static final String PROP_PERSISTENCE_DIRECTORY = "persistence.directory";
    public static final String PROP_DURABILITY_WAL_ENABLED = "durability.walEnabled";
    public static final String PROP_DURABILITY_WAL_FILE = "durability.walFile";
    public static final String PROP_DURABILITY_CHECKPOINT_INTERVAL = "durability.checkpointInterval";
    /**
     * The value of {@link #PROP_DURABILITY_CHECKPOINT_INTERVAL} that has the engine decide when a checkpoint pays (see
     * {@link dev.frostlake.persistence.CheckpointRule}), which a data directory starts with.
     */
    public static final String CHECKPOINT_AUTO = "auto";
    public static final String PROP_DURABILITY_WAL_REPLAY_STRICT = "durability.walReplayStrict";
    public static final String PROP_PERSISTENCE_AUTO_SAVE = "persistence.autoSave";
    public static final String PROP_PERSISTENCE_SAVE_INTERVAL_SECONDS = "persistence.saveIntervalSeconds";
    public static final String PROP_LOGGING_LEVEL = "logging.level";
    public static final String PROP_TASKS_AUTOSTART = "tasks.autostart";
    /** The most threads the task scheduler keeps, the ones for runs that wait for a lock included. */
    public static final String PROP_TASKS_MAX_THREADS = "tasks.maxThreads";
    /** The default of {@link #PROP_TASKS_MAX_THREADS}. */
    public static final int DEFAULT_TASKS_MAX_THREADS = 64;
    public static final String PROP_QUERY_HISTORY_SIZE = "query.history.size";
    /**
     * What the intermediate results of one statement may hold together, in megabytes; 0, the default, for no
     * limit. A statement that builds more is refused, and the sessions beside it go on.
     */
    public static final String PROP_QUERY_MEMORY_LIMIT_MB = "query.memory.limitMb";
    /**
     * Whether the statement that holds the most is stopped once the heap is nearly full, so that the sessions beside
     * it go on; on unless set to {@code false}.
     */
    public static final String PROP_QUERY_MEMORY_GUARD = "query.memory.guard";
    /** How many percent of the heap a full garbage collection may leave in use before a statement is stopped. */
    public static final String PROP_QUERY_MEMORY_GUARD_PERCENT = "query.memory.guardPercent";
    /** The default of {@link #PROP_QUERY_MEMORY_GUARD_PERCENT}. */
    public static final int DEFAULT_QUERY_MEMORY_GUARD_PERCENT = 90;
    /**
     * Which correlated subqueries are answered: {@code restricted}, the default, refuses the shapes an account
     * refuses, and {@code any} computes a correlated subquery for each outer row whatever its shape. The setting
     * also decides whether a LEFT or a FULL JOIN of a lateral subquery written without ON keeps the rows to its left
     * the subquery answers none for: dropped under {@code restricted}, kept under {@code any}.
     */
    public static final String PROP_QUERY_CORRELATED_SUBQUERIES = "query.correlatedSubqueries";
    public static final String PROP_QUERY_RESULT_CACHE_SIZE = "query.result.cache.size";
    /** How many cells (values, over every row) the results kept for RESULT_SCAN may hold together. */
    public static final String PROP_QUERY_RESULT_CACHE_CELLS = "query.result.cache.cells";
    /**
     * How many megabytes the results kept for RESULT_SCAN may hold together, by an estimate of their size, before the
     * oldest are let go; 0 for no limit.
     */
    public static final String PROP_QUERY_RESULT_CACHE_LIMIT_MB = "query.result.cache.limitMb";
    /** The megabytes the results kept for RESULT_SCAN may hold when the configuration names none. */
    public static final int DEFAULT_QUERY_RESULT_CACHE_LIMIT_MB = 256;
    /** The cell budget of the results kept for RESULT_SCAN when the configuration names none. */
    public static final int DEFAULT_QUERY_RESULT_CACHE_CELLS = 2_000_000;
    public static final String PROP_STAGE_S3_LOCAL_ROOT = "stage.s3.localRoot";
    /**
     * Opt-in for {@code file://} (and bare local-path) stage URLs and for a routine's IMPORTS that name a local path or
     * a URL rather than a stage, which a real account refuses.
     */
    public static final String PROP_STAGE_FILE_URL_ENABLED = "stage.file.urlEnabled";
    /**
     * Whether the engine refuses what gives a statement the server's own reach of its host: Java, Scala and Python
     * handlers, PUT and GET, and the local stage URLs and imports of {@link #PROP_STAGE_FILE_URL_ENABLED}. Off by
     * default.
     */
    public static final String PROP_HOST_LOCKDOWN = "host.lockdown";
    /**
     * The file holding the key that secrets are written to disk under: a secret's value in a snapshot and a
     * statement that sets a secret in the write-ahead log. None by default, and they are written as they are.
     */
    public static final String PROP_SECRETS_KEY_FILE = "secrets.keyFile";
    public static final String PROP_STAGE_S3_LOCAL_MAPPINGS = "stage.s3.localMappings";
    /** Opt-in: download an {@code s3://} file missing below the local root through an {@link S3ObjectSource}. */
    public static final String PROP_STAGE_S3_FETCH = "stage.s3.fetch";
    /** The AWS region the {@link S3ObjectSource} reads from; empty leaves it to the SDK's default chain. */
    public static final String PROP_STAGE_S3_REGION = "stage.s3.region";
    /** An S3-compatible endpoint the {@link S3ObjectSource} reads from instead of AWS; empty for AWS itself. */
    public static final String PROP_STAGE_S3_ENDPOINT = "stage.s3.endpoint";
    public static final String PROP_STAGE_INTERNAL_LOCAL_ROOT = "stage.internal.localRoot";
    public static final String PROP_PYTHON_VENV = "python.venv";
    /** How many GraalPy interpreters the JVM keeps for Python routines before a statement waits for one. */
    public static final String PROP_PYTHON_MAX_INTERPRETERS = "python.maxInterpreters";
    /** The default of {@link #PROP_PYTHON_MAX_INTERPRETERS}. */
    public static final int DEFAULT_PYTHON_MAX_INTERPRETERS = 4;

    // Default values
    private static final int DEFAULT_HTTP_PORT = 8080;
    private static final String DEFAULT_HTTP_HOST = "localhost";
    private static final int DEFAULT_MAX_CONNECTIONS = 100;
    private static final int DEFAULT_REST_SYNC_WAIT_MS = 30000;
    private static final int DEFAULT_REST_RESULT_RETENTION_MS = 3600000;
    private static final int DEFAULT_SESSION_IDLE_TIMEOUT_MINUTES = 240;
    /**
     * 256 MiB: more than any body the endpoints can run, whose statement text reads at most 100,000,000 characters
     * (the JSON reader's longest string), so the bound refuses only what could not have run.
     */
    private static final int DEFAULT_MAX_REQUEST_BYTES = 256 * 1024 * 1024;
    private static final int DEFAULT_SNOWFLAKE_KEPT_REQUESTS = 256;
    private static final String DEFAULT_SCHEMA = "PUBLIC";
    private static final String DEFAULT_ACCOUNT_ID = "ABC12345";
    // An account's NAME and its LOCATOR are different identifiers and a real account carries both —
    // measured, CURRENT_ACCOUNT() answers the locator and CURRENT_ACCOUNT_NAME() the name. The name
    // defaults to the locator so configuring one thing does not silently produce two.
    private static final String DEFAULT_ACCOUNT_NAME = DEFAULT_ACCOUNT_ID;
    private static final String DEFAULT_ORGANIZATION_NAME = "ABCORG";
    // Default connected user — picked up from the OS login (CURRENT_USER()), falling back to ADMIN.
    // An explicit `default.user` property still overrides this.
    private static final String DEFAULT_USER = System.getProperty("user.name", "ADMIN");
    // The BARE region, which is what a real account answers. The <region_group>.<region> spelling
    // (PUBLIC.AWS_US_EAST_1) is real but belongs to the rarer case — an organization spanning multiple
    // region groups — so it is reachable by configuring it, not the default.
    private static final String DEFAULT_REGION = "AWS_US_EAST_1";
    private static final String DEFAULT_STAGE_S3_LOCAL_ROOT =
        System.getProperty("user.home") + "/.frostlake_stages/s3";
    // Local root backing the implicit internal stages — the user stage (@~) and per-table stages (@%table),
    // which have no CREATE STAGE / URL. User stages live under <root>/users/<user>, table stages under
    // <root>/tables/<db.schema.table>.
    private static final String DEFAULT_STAGE_INTERNAL_LOCAL_ROOT =
        System.getProperty("user.home") + "/.frostlake_stages/internal";

    // Base directory for persisted data (catalog snapshot + per-table data + WAL). Overridable via the
    // SQL_ENGINE_DATA_DIR environment variable; otherwise defaults under the user's home directory, so a
    // default-configured engine never writes persistence files into the current working directory.
    private static final String DEFAULT_DATA_DIR = resolveDefaultDataDir();
    private static final String DEFAULT_PERSISTENCE_DIRECTORY = DEFAULT_DATA_DIR;
    /** The write-ahead log's name inside the persisted-data directory, when no file is configured for it. */
    private static final String WAL_FILE_NAME = "wal.log";

    private final Properties properties;
    /** The properties something set: a file, a system property, the application. The others hold their defaults. */
    private final Set<String> set = ConcurrentHashMap.newKeySet();

    public EngineConfig() {
        this.properties = new Properties();
        loadDefaults();
        loadConfiguration();
    }

    /**
     * Configuration of a named file: the built-in defaults under the file's settings, and nothing discovered beside it.
     *
     * @param configFilePath the properties file
     * @throws IllegalArgumentException when the file cannot be read: an engine that started on the defaults instead
     *     would run without everything the file was to set
     */
    public EngineConfig(final String configFilePath) {
        this.properties = new Properties();
        loadDefaults();
        try (InputStream is = new FileInputStream(configFilePath)) {
            load(is);
            logger.info("Loaded configuration from file: {}", configFilePath);
        } catch (final IOException | IllegalArgumentException unreadable) {
            final String reason = String.valueOf(unreadable.getMessage());
            throw new IllegalArgumentException("configuration file cannot be read: "
                + (reason.startsWith(configFilePath) ? reason : configFilePath + " (" + reason + ")"), unreadable);
        }
    }

    /**
     * Configuration with explicit programmatic overrides: the built-in defaults and any discovered
     * {@code frostlake.properties} (classpath / working directory / {@code ~/.frostlake}) load first,
     * then {@code overrides} apply last and win. Used by the {@code jdbc:frostlake:file:} URL to pin
     * persistence to the URL's directory regardless of ambient configuration, while ambient
     * conveniences (e.g. {@code python.venv}, stage mappings) still apply.
     */
    public EngineConfig(final Properties overrides) {
        this.properties = new Properties();
        loadDefaults();
        loadConfiguration();
        for (final String key : overrides.stringPropertyNames()) {
            setProperty(key, overrides.getProperty(key));
        }
    }

    /**
     * Resolve the default base directory for persisted data: the {@code SQL_ENGINE_DATA_DIR} environment
     * variable when set (and non-blank), otherwise {@code <user-home>/.frostlake_engine/data}. Package-visible
     * and pure (env value + home directory injected) so it is unit-testable without mutating the process
     * environment.
     */
    static String resolveDefaultDataDir(final String envValue, final String userHome) {
        if (envValue != null && !envValue.trim().isEmpty()) {
            return envValue.trim();
        }
        return userHome + "/.frostlake_engine/data";
    }

    private static String resolveDefaultDataDir() {
        return resolveDefaultDataDir(System.getenv("SQL_ENGINE_DATA_DIR"), System.getProperty("user.home"));
    }

    private void loadDefaults() {
        properties.setProperty(PROP_HTTP_PORT, String.valueOf(DEFAULT_HTTP_PORT));
        properties.setProperty(PROP_HTTP_HOST, DEFAULT_HTTP_HOST);
        properties.setProperty(PROP_HTTP_MAX_CONNECTIONS, String.valueOf(DEFAULT_MAX_CONNECTIONS));
        properties.setProperty(PROP_HTTP_REST_SYNC_WAIT_MS, String.valueOf(DEFAULT_REST_SYNC_WAIT_MS));
        properties.setProperty(PROP_HTTP_REST_RESULT_RETENTION_MS, String.valueOf(DEFAULT_REST_RESULT_RETENTION_MS));
        properties.setProperty(PROP_HTTP_SESSION_IDLE_TIMEOUT_MINUTES, String.valueOf(DEFAULT_SESSION_IDLE_TIMEOUT_MINUTES));
        properties.setProperty(PROP_SCHEMA_DEFAULT, DEFAULT_SCHEMA);
        properties.setProperty(PROP_ACCOUNT_ID, DEFAULT_ACCOUNT_ID);
        properties.setProperty(PROP_ACCOUNT_NAME, DEFAULT_ACCOUNT_NAME);
        properties.setProperty(PROP_ORGANIZATION_NAME, DEFAULT_ORGANIZATION_NAME);
        properties.setProperty(PROP_SNOWFLAKE_REGION, DEFAULT_REGION);
        properties.setProperty(PROP_CONSTRAINTS_ENFORCE_PRIMARY_KEY, "false");
        properties.setProperty(PROP_CONSTRAINTS_ENFORCE_UNIQUE_KEY, "false");
        properties.setProperty(PROP_CONSTRAINTS_ENFORCE_TYPES, "true");
        properties.setProperty(PROP_TIME_TRAVEL_ENABLED, "true");
        properties.setProperty(PROP_TRANSACTION_DEFERRED_APPLY, "true");
        properties.setProperty(PROP_TRANSACTION_DEADLOCK_DETECTION_SECONDS,
            String.valueOf(DEFAULT_DEADLOCK_DETECTION_SECONDS));
        properties.setProperty(PROP_COMMAND_REMOVE_ENABLED, "false");
        properties.setProperty(PROP_DEFAULT_USER, DEFAULT_USER);
        properties.setProperty(PROP_STORAGE_IN_MEMORY, "true");
        properties.setProperty(PROP_PERSISTENCE_ENABLED, "false");
        properties.setProperty(PROP_PERSISTENCE_DIRECTORY, DEFAULT_PERSISTENCE_DIRECTORY);
        properties.setProperty(PROP_DURABILITY_WAL_ENABLED, "false");
        properties.setProperty(PROP_DURABILITY_CHECKPOINT_INTERVAL, "0");
        properties.setProperty(PROP_DURABILITY_WAL_REPLAY_STRICT, "false");
        properties.setProperty(PROP_PERSISTENCE_AUTO_SAVE, "true");
        properties.setProperty(PROP_PERSISTENCE_SAVE_INTERVAL_SECONDS, "60");
        properties.setProperty(PROP_LOGGING_LEVEL, "INFO");
        properties.setProperty(PROP_QUERY_HISTORY_SIZE, "10000");
        properties.setProperty(PROP_QUERY_RESULT_CACHE_SIZE, "500");
        properties.setProperty(PROP_QUERY_RESULT_CACHE_CELLS, String.valueOf(DEFAULT_QUERY_RESULT_CACHE_CELLS));
        properties.setProperty(PROP_QUERY_RESULT_CACHE_LIMIT_MB, String.valueOf(DEFAULT_QUERY_RESULT_CACHE_LIMIT_MB));
        properties.setProperty(PROP_STAGE_S3_LOCAL_ROOT, DEFAULT_STAGE_S3_LOCAL_ROOT);
        properties.setProperty(PROP_STAGE_S3_LOCAL_MAPPINGS, "");
        properties.setProperty(PROP_STAGE_S3_FETCH, "false");
        properties.setProperty(PROP_STAGE_S3_REGION, "");
        properties.setProperty(PROP_STAGE_S3_ENDPOINT, "");
        properties.setProperty(PROP_STAGE_INTERNAL_LOCAL_ROOT, DEFAULT_STAGE_INTERNAL_LOCAL_ROOT);
    }

    private void loadConfiguration() {
        // Try to load from classpath first
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(DEFAULT_CONFIG_FILE)) {
            if (is != null) {
                load(is);
                logger.info("Loaded configuration from classpath: {}", DEFAULT_CONFIG_FILE);
            }
        } catch (final IOException e) {
            logger.debug("Could not load configuration from classpath: {}", e.getMessage());
        }

        // Try to load from user home directory (overrides classpath)
        final Path userConfigPath = Paths.get(USER_CONFIG_FILE);
        if (Files.exists(userConfigPath)) {
            loadConfigurationFromFile(USER_CONFIG_FILE);
        }

        // Allow system properties to override
        for (final String key : System.getProperties().stringPropertyNames()) {
            setProperty(key, System.getProperty(key));
        }
    }

    /** Reads a properties file over what is there. */
    private void load(final InputStream file) throws IOException {
        final Properties read = new Properties();
        read.load(file);
        for (final String key : read.stringPropertyNames()) {
            setProperty(key, read.getProperty(key));
        }
    }

    /** Reads a discovered file, which is optional: one that cannot be read is passed over with a warning. */
    private void loadConfigurationFromFile(final String filePath) {
        try (InputStream is = new FileInputStream(filePath)) {
            load(is);
            logger.info("Loaded configuration from file: {}", filePath);
        } catch (final IOException e) {
            logger.warn("Could not load configuration from file {}: {}", filePath, e.getMessage());
        }
    }

    public int getHttpPort() {
        return getIntProperty(PROP_HTTP_PORT, DEFAULT_HTTP_PORT);
    }

    public String getHttpHost() {
        return getProperty(PROP_HTTP_HOST, DEFAULT_HTTP_HOST);
    }

    /**
     * The HTTPS listener's port, or -1 where none is configured.
     *
     * @return the port
     */
    public int getHttpTlsPort() {
        return getIntProperty(PROP_HTTP_TLS_PORT, -1);
    }

    /**
     * Whether a session over HTTP starts only for a user who gives their password ({@code http.authentication}).
     *
     * @return true for {@code password}, false for {@code none} or nothing
     * @throws IllegalArgumentException for any other value: a server whose setting is misspelt must not start open
     */
    public boolean isHttpPasswordAuthentication() {
        final String value = getProperty(PROP_HTTP_AUTHENTICATION, "none").trim();
        if ("password".equalsIgnoreCase(value)) {
            return true;
        }
        if (value.isEmpty() || "none".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException(PROP_HTTP_AUTHENTICATION + " is 'none' or 'password', not '" + value + "'");
    }

    public String getHttpTlsKeystore() {
        return getProperty(PROP_HTTP_TLS_KEYSTORE, "");
    }

    public String getHttpTlsKeystorePassword() {
        return getProperty(PROP_HTTP_TLS_KEYSTORE_PASSWORD, "");
    }

    public String getHttpTlsKeystoreType() {
        return getProperty(PROP_HTTP_TLS_KEYSTORE_TYPE, "PKCS12");
    }

    /**
     * The origins whose pages the HTTP server answers, as {@code http.cors.allowedOrigins} lists them, a comma
     * apart: {@code https://localhost:18443,https://sheets.example.com}. None by default — the server takes no
     * credentials, so a page is served only when its origin is named here, and never by a wildcard.
     *
     * @return the origins, each as written
     */
    public List<String> getCorsAllowedOrigins() {
        final List<String> origins = new ArrayList<String>();
        final String listed = getProperty(PROP_HTTP_CORS_ALLOWED_ORIGINS, "");
        for (final String origin : listed.split(",")) {
            if (!origin.trim().isEmpty()) {
                origins.add(origin.trim());
            }
        }
        return origins;
    }

    /**
     * Whether the HTTP server serves the Workbench under {@code /ui/} and answers the requests that page sends
     * from the server's own origin. Off by default.
     *
     * @return true when {@code http.ui.enabled} is set to true
     */
    public boolean isHttpUiEnabled() {
        return Boolean.parseBoolean(getProperty(PROP_HTTP_UI_ENABLED, "false").trim());
    }

    public int getMaxConnections() {
        return getIntProperty(PROP_HTTP_MAX_CONNECTIONS, DEFAULT_MAX_CONNECTIONS);
    }

    /** How long a {@code /api/v2} request waits for its operation before it is answered 202 Accepted. */
    public int getRestSyncWaitMs() {
        return getIntProperty(PROP_HTTP_REST_SYNC_WAIT_MS, DEFAULT_REST_SYNC_WAIT_MS);
    }

    /** How long a {@code /api/v2} result handle stays fetchable after it was issued. */
    public int getRestResultRetentionMs() {
        return getIntProperty(PROP_HTTP_REST_RESULT_RETENTION_MS, DEFAULT_REST_RESULT_RETENTION_MS);
    }

    /**
     * The most bytes a request body may hold, as sent and once unzipped; 0 when bodies are not bounded.
     *
     * @return the bound in bytes, or 0
     */
    public int getMaxRequestBytes() {
        final int bytes = getIntProperty(PROP_HTTP_MAX_REQUEST_BYTES, DEFAULT_MAX_REQUEST_BYTES);
        return Math.max(0, bytes);
    }

    /**
     * How many requests' results the Snowflake driver endpoint keeps for the drivers to read by query id.
     *
     * @return the count, at least 1
     */
    public int getSnowflakeKeptRequests() {
        return Math.max(1, getIntProperty(PROP_HTTP_SNOWFLAKE_KEPT_REQUESTS, DEFAULT_SNOWFLAKE_KEPT_REQUESTS));
    }

    /**
     * How long an HTTP session may sit idle before the server ends it, in minutes; 0 when sessions never idle out.
     * A negative value keeps the default.
     */
    public int getSessionIdleTimeoutMinutes() {
        final int minutes = getIntProperty(PROP_HTTP_SESSION_IDLE_TIMEOUT_MINUTES, DEFAULT_SESSION_IDLE_TIMEOUT_MINUTES);
        return minutes < 0 ? DEFAULT_SESSION_IDLE_TIMEOUT_MINUTES : minutes;
    }

    /**
     * The database a new session stands in, or null where none is configured: the session then has no current
     * database until it names one, as a session of an account whose user has no default namespace.
     */
    public String getDefaultDatabase() {
        final String configured = getProperty(PROP_DATABASE_DEFAULT, null);
        // The SNOWFLAKE database is a share no session works in: named here, it is no landing database.
        return configured == null || configured.trim().isEmpty() || "SNOWFLAKE".equalsIgnoreCase(configured.trim())
            ? null : configured.trim();
    }

    public String getDefaultSchema() {
        return getProperty(PROP_SCHEMA_DEFAULT, DEFAULT_SCHEMA);
    }

    /** The account LOCATOR, which CURRENT_ACCOUNT() answers with. */
    public String getAccountId() {
        return getProperty(PROP_ACCOUNT_ID, DEFAULT_ACCOUNT_ID);
    }

    /**
     * The account NAME, which CURRENT_ACCOUNT_NAME() answers with — a different identifier from the
     * locator: measured on a real account, CURRENT_ACCOUNT() is PG65914 while CURRENT_ACCOUNT_NAME()
     * is WJ64893, and SHOW ACCOUNTS reports them in separate columns.
     */
    public String getAccountName() {
        return getProperty(PROP_ACCOUNT_NAME, getAccountId()).toUpperCase(Locale.ROOT);
    }

    /** The organization the account belongs to, which CURRENT_ORGANIZATION_NAME() answers with. */
    public String getOrganizationName() {
        return getProperty(PROP_ORGANIZATION_NAME, DEFAULT_ORGANIZATION_NAME).toUpperCase(Locale.ROOT);
    }

    /** Whether the engine registers itself as an account the other engines of its process can replicate from. */
    public boolean isReplicationRegistered() {
        return getBooleanProperty(PROP_REPLICATION_REGISTER, true);
    }

    /**
     * Whether the statement timeout of an interactive warehouse ends a statement.
     *
     * @return true for {@code interactiveWarehouse.statementTimeout=enforce}, the default; false for {@code report}
     * @throws IllegalArgumentException for any other value
     */
    public boolean endsInteractiveStatements() {
        final String value = getProperty(PROP_INTERACTIVE_STATEMENT_TIMEOUT, "enforce").trim();
        if ("enforce".equalsIgnoreCase(value)) {
            return true;
        }
        if ("report".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException(PROP_INTERACTIVE_STATEMENT_TIMEOUT + " is 'enforce' or 'report', not '"
            + value + "'");
    }

    /**
     * How long a refresh waits for the primary's account.
     *
     * @return the time in milliseconds, 60000 unless set
     */
    public int getReplicationCopyWaitMillis() {
        return getIntProperty(PROP_REPLICATION_COPY_WAIT_MILLIS, 60_000);
    }

    /**
     * Whether a replication statement that names an account the engine knows no peer for is refused.
     *
     * @return true for {@code replication.unknownAccounts=refuse}; false for {@code accept}, the default
     * @throws IllegalArgumentException for any other value
     */
    public boolean refusesUnknownReplicationAccounts() {
        final String value = getProperty(PROP_REPLICATION_UNKNOWN_ACCOUNTS, "accept").trim();
        if ("accept".equalsIgnoreCase(value)) {
            return false;
        }
        if ("refuse".equalsIgnoreCase(value)) {
            return true;
        }
        throw new IllegalArgumentException(PROP_REPLICATION_UNKNOWN_ACCOUNTS + " is 'accept' or 'refuse', not '"
            + value + "'");
    }

    public boolean isEnforcePrimaryKey() {
        return getBooleanProperty(PROP_CONSTRAINTS_ENFORCE_PRIMARY_KEY, false);
    }

    public boolean isEnforceUniqueKey() {
        return getBooleanProperty(PROP_CONSTRAINTS_ENFORCE_UNIQUE_KEY, false);
    }

    /**
     * When true (the default), DML coerces write values to the column type (VARCHAR(n) length enforcement,
     * numeric-string parsing, rejecting clearly-incompatible values), matching Snowflake. Set false to opt
     * out (lax typing). See docs/acid-snowflake-plan.md.
     */
    public boolean isEnforceTypes() {
        return getBooleanProperty(PROP_CONSTRAINTS_ENFORCE_TYPES, true);
    }

    public boolean isTimeTravelEnabled() {
        return getBooleanProperty(PROP_TIME_TRAVEL_ENABLED, true);
    }

    /**
     * How many row copies one table's time-travel window holds at most: every statement's snapshot keeps the rows it
     * changed, and once the window's snapshots hold more than this the oldest are dropped, the last two always kept.
     *
     * @return the bound, 1,000,000 by default
     */
    public int getTimeTravelMaxRetainedRows() {
        return getIntProperty(PROP_TIME_TRAVEL_MAX_RETAINED_ROWS, DEFAULT_TIME_TRAVEL_MAX_RETAINED_ROWS);
    }

    /**
     * When true (the default), window functions evaluate their argument once per partition row into
     * a per-batch vector and every output row's frame reads that vector — instead of re-evaluating
     * the argument for each frame row, which makes a running frame quadratic in expression walks.
     * Only volatile-free argument shapes are vectorized (anything else keeps the row path); set
     * false to force the per-frame-row path everywhere.
     */
    public boolean isWindowFrameVectorsEnabled() {
        return getBooleanProperty(PROP_EXECUTION_WINDOW_FRAME_VECTORS, true);
    }

    /**
     * When true (the default), DML buffers into a per-transaction write set and applies it on COMMIT
     * (deferred apply), giving real atomicity + READ COMMITTED across INSERT/UPDATE/DELETE/MERGE. Set to
     * false to use the legacy immediate-apply + undo-log path. See docs/acid-snowflake-plan.md.
     *
     * <p>Always true while the write-ahead log is on: the log holds the transactions in the order they commit, and
     * immediate apply lets a transaction read what another has written and not committed, which a replay in that
     * order answers otherwise.
     */
    public boolean isDeferredApply() {
        return isWalEnabled() || !isImmediateApplyAsked();
    }

    /** Whether {@code transaction.deferredApply} is set to false, followed or not (see {@link #isDeferredApply}). */
    public boolean isImmediateApplyAsked() {
        return !getBooleanProperty(PROP_TRANSACTION_DEFERRED_APPLY, true);
    }

    /**
     * Whether the sessions of a shared engine compute their DML statements beside each other (see
     * {@link #PROP_CONCURRENCY_PARALLEL_WRITES}); it takes deferred apply, which keeps a statement's changes its own
     * until it commits. Off unless set.
     */
    public boolean isParallelWrites() {
        return getBooleanProperty(PROP_CONCURRENCY_PARALLEL_WRITES, false) && isDeferredApply();
    }

    /**
     * How long, in seconds, a statement whose wait for a table or stream lock closes a deadlock waits before it is
     * refused as the deadlock's victim: 300 by default, about what an account takes to detect one.
     */
    public int getDeadlockDetectionSeconds() {
        return getIntProperty(PROP_TRANSACTION_DEADLOCK_DETECTION_SECONDS, DEFAULT_DEADLOCK_DETECTION_SECONDS);
    }

    /**
     * When true, {@code CREATE STAGE} accepts {@code file://} (and bare local-path) URLs backed by
     * the local filesystem, and a routine's IMPORTS may name a local path or a URL the loader resolves
     * itself — the local-development affordance. Off by default: a real account refuses those URLs and
     * imports, and the default surface matches it.
     */
    public boolean isStageFileUrlEnabled() {
        return getBooleanProperty(PROP_STAGE_FILE_URL_ENABLED, false) && !isHostLockdown();
    }

    /**
     * When true, the engine refuses every statement that would act with the server's own reach of its host: a
     * Java, Scala or Python handler is neither created nor run, PUT and GET are refused, and
     * {@code stage.file.urlEnabled} counts as off. SQL and JavaScript routines and stages under the configured
     * roots work as before. Off by default: an engine on its user's own machine is meant to reach it.
     */
    /** The megabytes a statement's intermediate results may hold together; 0 for no limit. */
    public long getQueryMemoryLimitMb() {
        return Math.max(0, getIntProperty(PROP_QUERY_MEMORY_LIMIT_MB, 0));
    }

    /** Whether the statement that holds the most is stopped once the heap is nearly full. */
    public boolean isMemoryGuardEnabled() {
        return getBooleanProperty(PROP_QUERY_MEMORY_GUARD, true);
    }

    /** How many percent of the heap may be in use before that, from 50 to 100. */
    public int getMemoryGuardPercent() {
        return Math.min(100, Math.max(50,
            getIntProperty(PROP_QUERY_MEMORY_GUARD_PERCENT, DEFAULT_QUERY_MEMORY_GUARD_PERCENT)));
    }

    /**
     * Whether a correlated subquery is refused for its shape, and a lateral subquery joined LEFT or FULL without ON
     * drops the rows it answers none for (see {@link #PROP_QUERY_CORRELATED_SUBQUERIES}).
     *
     * @return true for {@code query.correlatedSubqueries=restricted}, the default; false for {@code any}
     * @throws IllegalArgumentException for any other value
     */
    public boolean isCorrelatedSubqueriesRestricted() {
        final String value = getProperty(PROP_QUERY_CORRELATED_SUBQUERIES, "restricted").trim();
        if ("restricted".equalsIgnoreCase(value)) {
            return true;
        }
        if ("any".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException(PROP_QUERY_CORRELATED_SUBQUERIES + " is 'restricted' or 'any', not '"
            + value + "'");
    }

    public String getSecretsKeyFile() {
        return getProperty(PROP_SECRETS_KEY_FILE, "").trim();
    }

    public boolean isHostLockdown() {
        return getBooleanProperty(PROP_HOST_LOCKDOWN, false);
    }

    /**
     * When true, the destructive {@code REMOVE}/{@code RM @stage} command (which deletes the files backing a
     * stage on the local filesystem) is allowed. Off by default as a safety guard against accidental data
     * loss; enable via {@code command.removeEnabled=true}.
     */
    public boolean isRemoveCommandEnabled() {
        return getBooleanProperty(PROP_COMMAND_REMOVE_ENABLED, false);
    }

    public String getRegion() {
        return getProperty(PROP_SNOWFLAKE_REGION, DEFAULT_REGION);
    }

    public String getDefaultUser() {
        return getProperty(PROP_DEFAULT_USER, DEFAULT_USER).toUpperCase(Locale.ROOT);
    }

    public boolean isInMemoryStorage() {
        return getBooleanProperty(PROP_STORAGE_IN_MEMORY, true);
    }

    public String getLoggingLevel() {
        return getProperty(PROP_LOGGING_LEVEL, "INFO");
    }

    public boolean isPersistenceEnabled() {
        return getBooleanProperty(PROP_PERSISTENCE_ENABLED, false);
    }

    /**
     * Whether the engine arms the task scheduler as it finishes starting, so tasks left in the STARTED
     * state — typically by a restore, since that writes the state without arming anything — begin firing
     * on their schedule again.
     *
     * <p>Default FALSE, because starting it is not free and not always wanted: it spawns timer threads,
     * and task bodies start executing against restored data as soon as the engine is up, before anyone
     * has looked at the instance. An embedded engine inside someone else's process should generally
     * leave this alone and call {@code startTaskScheduler()} when it is ready; a long-running server
     * that is expected to pick up where it left off across restarts is what the flag is for.
     *
     * <p>Turning it off does not stop tasks from running — {@code ALTER TASK … RESUME} still starts the
     * scheduler by itself, and so does {@code ALTER ALERT … RESUME}. It decides whether ALREADY-resumed tasks and
     * alerts are armed at boot, and whether dynamic tables refresh on their target lag from then on: a dynamic
     * table starts no scheduler, so on an engine whose scheduler is down its lag passes unanswered.
     *
     * <p>The server of its own process ({@code DatabaseHttpServer.main}) starts with this on where the configuration
     * does not set it; {@code tasks.autostart=false} there keeps the scheduler down until a RESUME starts it.
     */
    public boolean isTaskSchedulerAutoStart() {
        return getBooleanProperty(PROP_TASKS_AUTOSTART, false);
    }

    /**
     * Whether the configuration says anything of {@code tasks.autostart}, on or off: a file, a system property or
     * the application set it. Where it says nothing an embedded engine leaves the scheduler down, and the server of
     * its own process starts it (see {@code ServerArguments}).
     *
     * @return true where the property is set
     */
    public boolean isTaskSchedulerAutoStartSet() {
        return properties.getProperty(PROP_TASKS_AUTOSTART) != null;
    }

    /**
     * The most threads the task scheduler keeps, {@code tasks.maxThreads}. Its timers - the tasks', the alerts',
     * the dynamic tables' sweep - fire on four threads; a scheduled run that waits for a lock another session's
     * transaction holds gets the scheduler a thread more for as long as it waits, so that the other timers keep
     * firing, and this bounds how many: past it a run that comes to wait waits on the thread it runs on. At
     * least 4.
     *
     * @return the bound, 64 by default
     */
    public int getTaskSchedulerMaxThreads() {
        return Math.max(4, getIntProperty(PROP_TASKS_MAX_THREADS, DEFAULT_TASKS_MAX_THREADS));
    }

    /**
     * The directory the engine keeps its data in, where one setting asks for it.
     *
     * @return the directory as it was set, or null for none
     */
    public String getDataDirectory() {
        final String configured = properties.getProperty(PROP_DATA_DIRECTORY);
        return configured == null || configured.trim().isEmpty() ? null : configured.trim();
    }

    /**
     * Whether something set a property - a file, a system property, the application - rather than leave it at its
     * default.
     *
     * @param key the property
     * @return true where it was set, to its default's value too
     */
    public boolean isSet(final String key) {
        return set.contains(key);
    }

    public String getPersistenceDirectory() {
        return getProperty(PROP_PERSISTENCE_DIRECTORY, DEFAULT_PERSISTENCE_DIRECTORY);
    }

    /**
     * When true, committed mutating statements are appended to a write-ahead log (fsync on commit) and
     * replayed on startup, so committed work survives a crash. Off by default — durability matters least
     * for the in-memory local/CI-testing use case. See docs/acid-snowflake-plan.md.
     */
    public boolean isWalEnabled() {
        return getBooleanProperty(PROP_DURABILITY_WAL_ENABLED, false);
    }

    /**
     * Where the write-ahead log is kept: the file {@code durability.walFile} names, else {@code wal.log} inside
     * the persisted-data directory, so a deployment that moves {@code persistence.directory} moves its log with
     * it.
     *
     * @return the log's path
     */
    public String getWalFile() {
        final String configured = properties.getProperty(PROP_DURABILITY_WAL_FILE);
        return configured != null && !configured.trim().isEmpty() ? configured.trim()
            : getPersistenceDirectory() + "/" + WAL_FILE_NAME;
    }

    /**
     * When true, an engine whose write-ahead-log recovery could not re-apply every logged transaction refuses to
     * start, and leaves the log as it was for a look at what failed. Off by default: recovery rolls back each
     * transaction it cannot replay, goes on with the rest, and reports what it left out through
     * {@code DatabaseEngine.getWalReplayFailures()}.
     */
    public boolean isWalReplayStrict() {
        return getBooleanProperty(PROP_DURABILITY_WAL_REPLAY_STRICT, false);
    }

    /**
     * When &gt; 0 and the WAL is enabled, the engine writes a checkpoint (a full state snapshot plus log
     * truncation) after this many committed transactions, bounding the log's growth and speeding recovery.
     * 0 (the default) disables automatic checkpointing — {@code DatabaseEngine.checkpoint()} can still be
     * called explicitly. {@code auto} is no count either: see {@link #isWalCheckpointAuto()}.
     */
    public int getWalCheckpointInterval() {
        return isWalCheckpointAuto() ? 0 : getIntProperty(PROP_DURABILITY_CHECKPOINT_INTERVAL, 0);
    }

    /**
     * Whether the engine writes a checkpoint when one pays, by what the log holds against the size of the last
     * checkpoint (see {@link dev.frostlake.persistence.CheckpointRule}), rather than after a number of transactions.
     *
     * @return true for {@code durability.checkpointInterval=auto}, which a data directory starts with
     */
    public boolean isWalCheckpointAuto() {
        return CHECKPOINT_AUTO.equalsIgnoreCase(getProperty(PROP_DURABILITY_CHECKPOINT_INTERVAL, "").trim());
    }

    public boolean isAutoSaveEnabled() {
        return getBooleanProperty(PROP_PERSISTENCE_AUTO_SAVE, true);
    }

    public int getSaveIntervalSeconds() {
        return getIntProperty(PROP_PERSISTENCE_SAVE_INTERVAL_SECONDS, 60);
    }

    public int getQueryHistorySize() {
        return getIntProperty(PROP_QUERY_HISTORY_SIZE, 10000);
    }

    public int getQueryResultCacheSize() {
        return getIntProperty(PROP_QUERY_RESULT_CACHE_SIZE, 200);
    }

    /**
     * How many cells the results kept for RESULT_SCAN may hold together before the oldest are let go.
     *
     * @return the budget
     */
    public long getQueryResultCacheCells() {
        return getIntProperty(PROP_QUERY_RESULT_CACHE_CELLS, DEFAULT_QUERY_RESULT_CACHE_CELLS);
    }

    /**
     * How many bytes the results kept for RESULT_SCAN may hold together, by an estimate, before the oldest are let go.
     *
     * @return the budget, {@link Long#MAX_VALUE} for no limit
     */
    public long getQueryResultCacheBytes() {
        final long megabytes = getIntProperty(PROP_QUERY_RESULT_CACHE_LIMIT_MB, DEFAULT_QUERY_RESULT_CACHE_LIMIT_MB);
        return megabytes <= 0 ? Long.MAX_VALUE : megabytes * 1024L * 1024L;
    }

    /**
     * Local filesystem base for resolving {@code s3://bucket/key} references (an unmapped key resolves to
     * {@code <root>/bucket/key}). Lets JARs that live in S3-backed stages in production be loaded from local
     * disk for local/CI testing. Defaults to {@code ~/.frostlake_stages/s3}. See {@link S3PathResolver}.
     */
    public String getStageS3LocalRoot() {
        return getProperty(PROP_STAGE_S3_LOCAL_ROOT, DEFAULT_STAGE_S3_LOCAL_ROOT);
    }

    /**
     * Local filesystem root backing the internal stages — the user stage ({@code @~}), the per-table stages
     * ({@code @%table}) and the named internal stages. User stages resolve to {@code <root>/users/<user>}, table
     * stages to {@code <root>/tables/<db.schema.table>}, for an engine with a write-ahead log or snapshot persistence
     * when a root is configured — without one, such an engine keeps the tree in {@code stages} inside its data
     * directory; any other engine keeps the same tree in a directory of its own below the root, deleted when it shuts
     * down. Defaults to {@code ~/.frostlake_stages/internal}.
     */
    public String getStageInternalLocalRoot() {
        return getProperty(PROP_STAGE_INTERNAL_LOCAL_ROOT, DEFAULT_STAGE_INTERNAL_LOCAL_ROOT);
    }

    /**
     * Whether the internal stage root is the default one rather than one configured: an engine whose data outlives
     * it then keeps its stages in {@code stages} inside its data directory.
     *
     * @return whether no root of its own is configured
     */
    public boolean isStageInternalLocalRootDefault() {
        return DEFAULT_STAGE_INTERNAL_LOCAL_ROOT.equals(getStageInternalLocalRoot());
    }

    /**
     * Explicit {@code s3://}-prefix → local-directory overrides for S3 resolution: {@code ';'}-separated
     * {@code s3prefix=localdir} pairs (longest matching prefix wins). Empty by default. See {@link S3PathResolver}.
     */
    public String getStageS3LocalMappings() {
        return getProperty(PROP_STAGE_S3_LOCAL_MAPPINGS, "");
    }

    /**
     * Whether an {@code s3://} file missing below the local root is downloaded before the engine reads it, through the
     * {@link S3ObjectSource} on the classpath (the {@code frostlake-cloud-aws} module's AWS SDK one). Off by default: the
     * local root then stands in for S3 on its own, as before. See {@link S3PathResolver}.
     */
    public boolean isStageS3Fetch() {
        return getBooleanProperty(PROP_STAGE_S3_FETCH, false);
    }

    /** The AWS region an {@link S3ObjectSource} reads from; empty (the default) leaves it to the SDK's default chain. */
    public String getStageS3Region() {
        return getProperty(PROP_STAGE_S3_REGION, "");
    }

    /**
     * An S3-compatible endpoint (a URI) an {@link S3ObjectSource} reads from instead of AWS, for a local object store
     * or a test double; empty (the default) for AWS.
     */
    public String getStageS3Endpoint() {
        return getProperty(PROP_STAGE_S3_ENDPOINT, "");
    }

    /**
     * A GraalPy virtual environment whose installed packages (numpy, pandas, ...) become importable from
     * Python UDF/procedure handlers — the local stand-in for Snowflake's {@code PACKAGES=(...)} clause.
     * Points at the venv directory produced by the graalpy-maven-plugin ({@code <externalDirectory>/venv});
     * empty (the default) leaves the embedded interpreter on its standard library only.
     */
    public String getPythonVenv() {
        return getProperty(PROP_PYTHON_VENV, "");
    }

    /**
     * How many GraalPy interpreters the JVM builds before a statement that runs Python waits for one another
     * statement lets go, {@code python.maxInterpreters}: each keeps every module its routines imported for the
     * JVM's lifetime, so the number bounds what Python holds of the heap. A statement that cannot wait - it holds
     * part of the engine other statements need to finish - is given one past the bound, closed as it ends. At
     * least 1.
     *
     * @return the bound, 4 by default
     */
    public int getPythonMaxInterpreters() {
        return Math.max(1, getIntProperty(PROP_PYTHON_MAX_INTERPRETERS, DEFAULT_PYTHON_MAX_INTERPRETERS));
    }

    public String getProperty(final String key, final String defaultValue) {
        return properties.getProperty(key, defaultValue);
    }

    public int getIntProperty(final String key, final int defaultValue) {
        final String value = properties.getProperty(key);
        if (value != null) {
            try {
                return Integer.parseInt(value.trim());
            } catch (final NumberFormatException e) {
                logger.warn("Invalid integer value for property {}: {}", key, value);
            }
        }
        return defaultValue;
    }

    /**
     * Whether clustering keys are in force (see {@link #PROP_STORAGE_CLUSTERING}); on unless set.
     *
     * @return whether scans keep and read chunk statistics of clustering keys
     */
    public boolean isStorageClustering() {
        return getBooleanProperty(PROP_STORAGE_CLUSTERING, true);
    }

    /**
     * Whether stored rows share the objects of equal plain values (see {@link #PROP_STORAGE_SHARED_CELLS}); off
     * unless set.
     *
     * @return whether rows are stored through the shared values of their columns
     */
    public boolean isStorageSharedCells() {
        return getBooleanProperty(PROP_STORAGE_SHARED_CELLS, false);
    }

    /**
     * Whether dynamic tables refresh by the change of their input where their query allows it (see
     * {@link #PROP_DYNAMIC_TABLES_DELTA_REFRESH}); on unless set.
     *
     * @return whether a refresh may follow the change of the table's input
     */
    public boolean isDynamicTableDeltaRefresh() {
        return getBooleanProperty(PROP_DYNAMIC_TABLES_DELTA_REFRESH, true);
    }

    /**
     * Whether a dynamic table's refresh by the change of its input is checked against its whole query (see
     * {@link #PROP_DYNAMIC_TABLES_VERIFY_DELTA}); off unless set.
     *
     * @return whether each such refresh is computed both ways and compared
     */
    public boolean isVerifyDynamicTableDelta() {
        return getBooleanProperty(PROP_DYNAMIC_TABLES_VERIFY_DELTA, false);
    }

    /**
     * Whether a dynamic table's refresh by the change of its input computes beside the sessions' requests (see
     * {@link #PROP_DYNAMIC_TABLES_REFRESH_BESIDE_REQUESTS}); on unless set.
     *
     * @return whether such a refresh lets the engine go while it computes
     */
    public boolean isDynamicTableRefreshBesideRequests() {
        return getBooleanProperty(PROP_DYNAMIC_TABLES_REFRESH_BESIDE_REQUESTS, true);
    }

    public boolean getBooleanProperty(final String key, final boolean defaultValue) {
        final String value = properties.getProperty(key);
        if (value != null) {
            return Boolean.parseBoolean(value.trim());
        }
        return defaultValue;
    }

    public void setProperty(final String key, final String value) {
        properties.setProperty(key, value);
        set.add(key);
    }

    public Properties getProperties() {
        return new Properties(properties);
    }
}
