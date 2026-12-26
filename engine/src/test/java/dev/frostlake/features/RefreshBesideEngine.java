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
package dev.frostlake.features;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefreshRecord;
import dev.frostlake.metastore.model.RefreshTrigger;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.persistence.WriteAheadLog;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An engine that serves two sessions, for the tests of refreshes that compute with the engine let go: the session
 * that refreshes, and another whose statements run while a refresh computes. With the switch off it is the engine
 * the tests compare with: there a refresh holds the engine while it computes, so the statements that ran beside a
 * computation on the first engine run after the refresh on this one, which is the order the first engine must
 * answer as.
 */
public final class RefreshBesideEngine {

    /** The refreshes kept, oldest first: what each did, without its times. */
    public static final String HISTORY = """
        SELECT name, state, refresh_action, refresh_trigger, statistics:numInsertedRows::INT,
               statistics:numDeletedRows::INT, statistics:numCopiedRows::INT, statistics:numAddedPartitions::INT,
               statistics:numRemovedPartitions::INT, inputs_with_changed_data::STRING,
               last_completed_dependency:qualified_name::STRING
        FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY())
        ORDER BY refresh_start_time""";

    /** Where the engines made from now on keep a write-ahead log each, or null for engines that keep none. */
    private static final ThreadLocal<Path> LOGS = new ThreadLocal<Path>();
    private static final AtomicInteger MADE = new AtomicInteger();

    private final ConcurrentDatabaseEngine concurrent;
    private final Properties properties;
    private final Path log;
    private final SessionContext refresher;
    private final SessionContext other;
    private final RefreshBesideWatch watch = new RefreshBesideWatch();

    /**
     * @param parallelWrites whether sessions compute their statements beside each other
     * @param beside         whether a refresh by change lets the engine go while it computes
     * @param settings       further properties, name and value in turn
     */
    public RefreshBesideEngine(final boolean parallelWrites, final boolean beside, final String... settings) {
        properties = new Properties();
        log = keepLog(properties);
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_DYNAMIC_TABLES_REFRESH_BESIDE_REQUESTS, String.valueOf(beside));
        for (int i = 0; i < settings.length; i += 2) {
            properties.setProperty(settings[i], settings[i + 1]);
        }
        concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        concurrent.getEngine().getExecutor().listenToRefreshesBeside(watch);
        refresher = concurrent.createSession();
        other = concurrent.createSession();
        say("CREATE DATABASE rb_db");
        say("USE SCHEMA rb_db.public");
        sayOther("USE SCHEMA rb_db.public");
        say("CREATE WAREHOUSE rb_wh");
    }

    /**
     * Skips a test where every engine of the JVM is made to check each refresh by change against its whole query
     * ({@code -DdynamicTables.verifyDelta=true}): a refresh whose input is written while it computes is then
     * computed again holding the engine, so that what it publishes is no longer of its look, which is what the
     * tests of this helper tell.
     */
    public static void assumeRefreshesAreNotAllChecked() {
        Assumptions.assumeTrue(System.getProperty(EngineConfig.PROP_DYNAMIC_TABLES_VERIFY_DELTA) == null,
            "every refresh by change is checked against its whole query, by a system property");
    }

    /**
     * The engines the calling thread's test makes from now on keep a write-ahead log, each in a directory of its own.
     * Each is compared with a restart of it as it is shut down: what the log brings back are its dynamic tables and
     * their history as they stand.
     *
     * @param directory where the logs go, or null for engines that keep none again
     */
    public static void keepLogs(final Path directory) {
        if (directory == null) {
            LOGS.remove();
        } else {
            LOGS.set(directory);
        }
    }

    /**
     * Makes an engine's configuration keep a write-ahead log where the calling thread's test asked for it.
     *
     * @param settings the engine's configuration
     * @return the log's directory, or null where the engine keeps none
     */
    public static Path keepLog(final Properties settings) {
        final Path logs = LOGS.get();
        return logs == null ? null : keepLogIn(settings, logs.resolve("engine-" + MADE.incrementAndGet()));
    }

    private static Path keepLogIn(final Properties settings, final Path directory) {
        try {
            Files.createDirectories(directory.resolve("stages"));
        } catch (final IOException unmade) {
            throw new UncheckedIOException(unmade);
        }
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, directory.resolve("wal.log").toString());
        return directory;
    }

    /** What an engine opened on a copy of the log holds is what this one holds. */
    private void requireTheLogToHoldTheSame() {
        final Properties again = new Properties();
        again.putAll(properties);
        final Path copy = keepLogIn(again, log.resolveSibling(log.getFileName() + "-restarted"));
        try {
            Files.copy(WriteAheadLog.fileOf(log.resolve("wal.log")), copy.resolve("wal.log"));
        } catch (final IOException uncopied) {
            throw new UncheckedIOException(uncopied);
        }
        final ConcurrentDatabaseEngine restarted = new ConcurrentDatabaseEngine(new EngineConfig(again));
        try {
            Assertions.assertEquals(Collections.emptyList(), restarted.getEngine().getWalReplayFailures());
            Assertions.assertEquals(held(concurrent), held(restarted), "what the log brings back");
        } finally {
            restarted.shutdown();
        }
    }

    /** Every dynamic table's rows in order, with their identities and partitions, and the refresh history. */
    private static String held(final ConcurrentDatabaseEngine engine) {
        final Map<String, String> held = new TreeMap<String, String>();
        for (final Schema schema : engine.getEngine().getCatalog().getDatabase("RB_DB").getAllSchemas()) {
            for (final DynamicTable table : schema.getDynamicTables()) {
                held.put(schema.getName() + "." + table.getName(), table.lastRefresh().getRows() + " "
                    + table.lastRefresh().getRowIds() + " " + table.partitions().values() + " "
                    + table.getLastRefreshedTime() + "\n");
            }
        }
        for (final DynamicTableRefreshRecord record
                : engine.getEngine().getCatalog().getDynamicTableRefreshHistory().records()) {
            if (record.getTrigger() != RefreshTrigger.CREATION) {
                held.put("refresh " + record.getStart() + " of " + record.getTable(), record.getAction() + " "
                    + record.getQueryId() + " " + record.getEnd() + " " + Arrays.toString(record.getChanged()) + "\n");
            }
        }
        return held.toString();
    }

    /** The engine. */
    public ConcurrentDatabaseEngine concurrent() {
        return concurrent;
    }

    /** What follows the refreshes that compute with the engine let go. */
    public RefreshBesideWatch watch() {
        return watch;
    }

    /** A dynamic table of the test's schema. */
    public DynamicTable table(final String name) {
        return concurrent.getEngine().getCatalog().getDatabase("RB_DB").getSchema("PUBLIC").getDynamicTable(name);
    }

    /** How many rows each micro-partition of a dynamic table holds, least first. */
    public List<Long> partitionSizes(final String name) {
        final List<Long> sizes = new ArrayList<Long>();
        try {
            sizes.addAll(table(name).partitions().values());
        } catch (final RuntimeException gone) {
            return sizes;
        }
        Collections.sort(sizes);
        return sizes;
    }

    /** A statement of the refreshing session: its rows as {@code a|b ;; c|d}, or {@code REFUSED} and the refusal. */
    public String say(final String sql) {
        return say(refresher, sql);
    }

    /** A statement of the other session. */
    public String sayOther(final String sql) {
        return say(other, sql);
    }

    private String say(final SessionContext session, final String sql) {
        try {
            final ResultSet rows = concurrent.executeQuery(sql, session);
            if (rows == null) {
                return "";
            }
            final StringBuilder out = new StringBuilder();
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /**
     * Refreshes a dynamic table while the other session runs statements: beside the computation where the refresh
     * lets the engine go, and after the refresh where it does not.
     *
     * @param table     the table to refresh
     * @param computing the table whose computation the statements run beside: {@code table}, or one it reads
     * @param meanwhile the other session's statements
     * @return what the refresh answered without its data timestamp, then what each statement answered
     * @throws InterruptedException when the calling thread is interrupted
     */
    public List<String> refresh(final String table, final String computing, final String... meanwhile)
            throws InterruptedException {
        final List<String> answers = new ArrayList<String>();
        final String[] said = new String[meanwhile.length];
        final boolean beside = concurrent.getEngine().getConfig().isDynamicTableRefreshBesideRequests();
        if (beside && meanwhile.length > 0) {
            watch.during(computing, new Runnable() {
                @Override
                public void run() {
                    for (int i = 0; i < meanwhile.length; i++) {
                        said[i] = sayOther(meanwhile[i]);
                    }
                }
            });
        }
        answers.add(withoutDataTimestamp(say("ALTER DYNAMIC TABLE " + table + " REFRESH")));
        if (beside) {
            watch.finish();
        } else {
            for (int i = 0; i < meanwhile.length; i++) {
                said[i] = sayOther(meanwhile[i]);
            }
        }
        for (int i = 0; i < said.length; i++) {
            // Another session's refresh answers with the moment its data is as of, which no two runs share.
            answers.add(meanwhile[i].endsWith(" REFRESH") ? withoutDataTimestamp(said[i]) : said[i]);
        }
        return answers;
    }

    /** A refresh's answer without its last column, the moment its data is as of. */
    public static String withoutDataTimestamp(final String answer) {
        return answer.startsWith("REFUSED") || answer.lastIndexOf('|') < 0 ? answer
            : answer.substring(0, answer.lastIndexOf('|'));
    }

    /** Ends the engine. */
    public void shutdown() {
        try {
            if (log != null) {
                requireTheLogToHoldTheSame();
            }
        } finally {
            concurrent.shutdown();
        }
    }
}
