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

package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.features.RefreshBesideEngine;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Engines that keep a write-ahead log, for the tests of refreshes that are logged as what they publish. A crash is a
 * copy of an engine's data directory taken while it runs: what a process that ended there would leave, since every
 * record is on disk before its statement answers. An engine opened on the copy is what a restart gives.
 */
final class LoggedRefreshEngines {

    private final Path root;
    private final boolean parallelWrites;
    private final List<RefreshBesideEngine> open = new ArrayList<RefreshBesideEngine>();
    private int copies;

    LoggedRefreshEngines(final Path root, final boolean parallelWrites) {
        this.root = root;
        this.parallelWrites = parallelWrites;
    }

    /** An engine on a directory of the test's, whether a refresh lets the engine go while it computes or not. */
    RefreshBesideEngine on(final Path directory, final boolean beside, final String... settings) {
        try {
            Files.createDirectories(directory.resolve("stages"));
        } catch (final IOException unmade) {
            throw new UncheckedIOException(unmade);
        }
        final String[] all = new String[settings.length + 4];
        all[0] = EngineConfig.PROP_DURABILITY_WAL_ENABLED;
        all[1] = "true";
        all[2] = EngineConfig.PROP_DURABILITY_WAL_FILE;
        all[3] = directory.resolve("wal.log").toString();
        System.arraycopy(settings, 0, all, 4, settings.length);
        final RefreshBesideEngine engine = new RefreshBesideEngine(parallelWrites, beside, all);
        open.add(engine);
        return engine;
    }

    /** What a process that ended now would leave of the engine on a directory. */
    Path crash(final Path directory) {
        final Path copy = root.resolve("crash-" + copies++);
        try {
            copy(directory, copy);
        } catch (final IOException uncopied) {
            throw new UncheckedIOException(uncopied);
        }
        return copy;
    }

    private static void copy(final Path from, final Path to) throws IOException {
        if (!Files.isDirectory(from)) {
            Files.copy(from, to);
            return;
        }
        Files.createDirectories(to);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(from)) {
            for (final Path file : files) {
                copy(file, to.resolve(file.getFileName().toString()));
            }
        }
    }

    /** The engine a restart after a crash gives, everything the log held brought back. */
    RefreshBesideEngine recovered(final Path directory) {
        final RefreshBesideEngine engine = on(crash(directory), true);
        assertEquals(new ArrayList<WalReplayFailure>(), engine.concurrent().getEngine().getWalReplayFailures());
        return engine;
    }

    /** The names of the files in a directory of an engine's, or none where it is not there. */
    static List<String> files(final Path directory) throws IOException {
        return files(directory, "*");
    }

    /** The checkpoints beside an engine's log. */
    static List<String> checkpoints(final Path data) throws IOException {
        return files(data.resolve("wal-checkpoints"), "cp-*");
    }

    private static List<String> files(final Path directory, final String glob) throws IOException {
        final List<String> names = new ArrayList<String>();
        if (Files.isDirectory(directory)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, glob)) {
                for (final Path file : files) {
                    names.add(file.getFileName().toString());
                }
            }
        }
        return names;
    }

    /** The kinds of the records an engine's log holds, in order. */
    List<WalRecordType> records(final Path directory) throws IOException {
        final List<WalRecordType> kinds = new ArrayList<WalRecordType>();
        final WriteAheadLog log = new WriteAheadLog(crash(directory).resolve("wal.log"));
        try {
            for (final WalRecord record : log.readAll()) {
                kinds.add(record.getType());
            }
        } finally {
            log.close();
        }
        return kinds;
    }

    /**
     * Everything a dynamic table is to a reader and to its next refresh, but for what a restart draws anew: its rows
     * in order with the class of each value, their identities, how many lie in each micro-partition, how many
     * refreshes it keeps and when the last ran, and its data timestamp.
     */
    static String picture(final RefreshBesideEngine engine, final String name) {
        final DynamicTable table = engine.table(name);
        final StringBuilder told = new StringBuilder();
        final DynamicTableRefresh last = table.lastRefresh();
        for (int i = 0; i < last.size(); i++) {
            for (final Object value : last.rowAt(i)) {
                told.append(value).append(value == null ? "" : "(" + value.getClass().getSimpleName() + ")").append(", ");
            }
            told.append(last.rowIdAt(i)).append('\n');
        }
        told.append(engine.say("SELECT * FROM " + name)).append('\n');
        told.append(table.partitions().values()).append('\n');
        told.append(table.getRefreshImage()).append('\n');
        // The refresh a CREATE runs is run again by a replay, as of the statement's instant.
        final int refreshes = table.getRefreshes().size();
        told.append(refreshes).append(' ').append(refreshes > 1 ? last.getMillis() : 0L);
        return told.append('\n').append(table.getLastRefreshedTime()).append(' ').append(table.getRefreshedRows())
            .append(' ').append(table.isReinitRequested()).toString();
    }

    /** Every refresh of the history but the ones a CREATE ran, with its times. */
    static String history(final RefreshBesideEngine engine) {
        return engine.say("""
            SELECT name, state, state_code, state_message, query_id, data_timestamp, refresh_start_time,
                   refresh_end_time, completion_target, statistics, refresh_action, refresh_trigger, target_lag_sec,
                   warehouse, reinit_reason, inputs_with_changed_data, last_completed_dependency
            FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY())
            WHERE refresh_trigger <> 'CREATION' ORDER BY refresh_start_time, name""");
    }

    /** Runs one round of the schedule's refreshes, every lag passed. */
    static void sweep(final RefreshBesideEngine engine) {
        final DatabaseEngine served = engine.concurrent().getEngine();
        served.getTaskScheduler().sweepDynamicTables(Instant.now().plusSeconds(7200));
    }

    /** Ends every engine opened. */
    void shutdown() {
        for (final RefreshBesideEngine engine : open) {
            engine.shutdown();
        }
    }
}
