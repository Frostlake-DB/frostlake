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

package dev.frostlake.stream;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamVersion;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stream's backlog lists the versions of its table the oldest first, whichever of two transactions committed
 * first. Where a commit writes its rows, the versions are the commits', in their order. Where DML applies at once
 * ({@code transaction.deferredApply=false}) a version is its statement's - the table changed then - and is written
 * into the stream by its transaction's COMMIT, so a transaction that commits after one whose statement ran later
 * writes the older version last: the backlog still lists it first, a restart keeps that, and reading the stream
 * takes both off the backlog.
 *
 * <p>The versions' places are read from the stream itself, so the class is embedded-only.
 */
public class VersionsListedOldestFirstTest {

    private static final String BACKLOG =
        "SELECT DML_MODE, ROWS_ADDED, ROWS_REMOVED FROM TABLE(SYSTEM$STREAM_BACKLOG('d.PUBLIC.s'))";

    @TempDir
    Path dir;

    private ConcurrentDatabaseEngine engine;

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private EngineConfig config(final boolean deferredApply, final boolean parallelWrites) {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        cfg.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, String.valueOf(deferredApply));
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dir.toString());
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        return cfg;
    }

    private List<String> rows(final String sql, final SessionContext session) {
        final List<String> rows = new ArrayList<String>();
        for (final Row row : engine.executeQuery(sql, session).getRows()) {
            rows.add(String.valueOf(row.getValues()));
        }
        return rows;
    }

    /** The places among the offsets of the versions the stream lists, as it lists them. */
    private List<Long> places() {
        final Stream stream = engine.getEngine().getCatalog().getDatabase("D").getSchema("PUBLIC").getStream("S");
        final List<Long> places = new ArrayList<Long>();
        for (final StreamVersion version : stream.getPendingVersions()) {
            places.add(Long.valueOf(version.getSequence()));
        }
        return places;
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false"})
    public void theOlderVersionIsListedFirstWhicheverTransactionCommitsFirst(final boolean deferredApply,
                                                                             final boolean parallelWrites)
            throws IOException {
        Files.createDirectories(dir.resolve("stages"));
        engine = new ConcurrentDatabaseEngine(config(deferredApply, parallelWrites));
        final SessionContext first = engine.createSession();
        final SessionContext second = engine.createSession();
        engine.execute("CREATE DATABASE d", first);
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)", first);
        engine.execute("CREATE TABLE d.PUBLIC.sink (i INT)", first);
        engine.execute("CREATE STREAM d.PUBLIC.s ON TABLE d.PUBLIC.t", first);
        engine.execute("BEGIN", first);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1), (2)", first);
        engine.execute("BEGIN", second);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (3)", second);
        // The transaction whose statement ran last commits first.
        engine.execute("COMMIT", second);
        engine.execute("COMMIT", first);
        // The table's versions as they came to be: the commits' one by one, or the statements' where they apply at
        // once - the table held two rows, then three.
        final List<String> backlog = deferredApply
            ? Arrays.asList("[INSERT, 1, 0]", "[INSERT, 3, 1]")
            : Arrays.asList("[INSERT, 2, 0]", "[INSERT, 3, 2]");
        assertEquals(backlog, rows(BACKLOG, first));
        final List<Long> places = places();
        final List<Long> ascending = new ArrayList<Long>(places);
        Collections.sort(ascending);
        assertEquals(2, places.size());
        assertEquals(ascending, places, "the oldest first");
        assertEquals(Arrays.asList("[true]"), rows("SELECT SYSTEM$STREAM_HAS_DATA('d.PUBLIC.s')", second));

        // A restart from the save lists them as they were listed.
        engine.shutdown();
        engine = new ConcurrentDatabaseEngine(config(deferredApply, parallelWrites));
        final SessionContext after = engine.createSession();
        assertEquals(backlog, rows(BACKLOG, after));
        assertEquals(places, places());

        // Reading the stream takes every version off the backlog, wherever each stood.
        engine.execute("INSERT INTO d.PUBLIC.sink SELECT i FROM d.PUBLIC.s", after);
        assertEquals(Arrays.asList("[1]", "[2]", "[3]"), rows("SELECT i FROM d.PUBLIC.sink ORDER BY i", after));
        assertEquals(Collections.<String>emptyList(), rows(BACKLOG, after));
        assertEquals(Arrays.asList("[false]"), rows("SELECT SYSTEM$STREAM_HAS_DATA('d.PUBLIC.s')", after));
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (4)", after);
        assertEquals(Arrays.asList("[INSERT, 4, 3]"), rows(BACKLOG, after));
    }
}
