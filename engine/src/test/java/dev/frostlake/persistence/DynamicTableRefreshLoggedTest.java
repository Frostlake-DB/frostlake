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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An engine that keeps a write-ahead log keeps each refresh of a dynamic table as what it published: no checkpoint is
 * written for it, and a restart brings back the rows, their identities and micro-partitions, the refresh history, the
 * streams and the points in time as they were, without running the table's query - and the next refresh goes on from
 * there as it would have without the restart.
 */
public class DynamicTableRefreshLoggedTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = rb_wh REFRESH_MODE = INCREMENTAL AS ";
    private static final String LATEST = "SELECT id, k, v, doc FROM src QUALIFY 1 = ROW_NUMBER() OVER"
        + " (PARTITION BY k ORDER BY id DESC)";
    private static final String[] TABLES = {"LATEST", "BIG", "CHAINED", "GROUPED", "JOINED", "WHOLE", "SEEN"};

    @TempDir
    Path dir;

    private LoggedRefreshEngines engines;
    private Path data;

    @AfterEach
    public void tearDown() {
        if (engines != null) {
            engines.shutdown();
        }
    }

    private RefreshBesideEngine start(final boolean parallelWrites, final String... settings) {
        RefreshBesideEngine.assumeRefreshesAreNotAllChecked();
        engines = new LoggedRefreshEngines(dir, parallelWrites);
        data = dir.resolve("data");
        final RefreshBesideEngine engine = engines.on(data, true, settings);
        engine.say("CREATE TABLE src (id INT, k VARCHAR, v NUMBER(10,2), doc OBJECT)");
        write(engine, 1, "a");
        write(engine, 2, "a");
        write(engine, 3, "b");
        write(engine, 4, "d");
        return engine;
    }

    private static void write(final RefreshBesideEngine engine, final int id, final String key) {
        assertEquals("1", engine.say("INSERT INTO src SELECT " + id + ", '" + key + "', " + id
            + ".50, OBJECT_CONSTRUCT('id', " + id + ", 'tags', ARRAY_CONSTRUCT('" + key + "', NULL))"));
    }

    /** Tables of every way a refresh takes: by key, by row, over a dynamic table, by the whole query, in FULL. */
    private static void createTables(final RefreshBesideEngine engine) {
        engine.say("CREATE TABLE names (k VARCHAR, name VARCHAR)");
        engine.say("INSERT INTO names VALUES ('a', 'Ann'), ('b', 'Bob')");
        engine.say("CREATE VIEW seen_view AS SELECT s.k, n.name FROM src s JOIN names n ON n.k = s.k");
        final String[] created = {
            "CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST,
            "CREATE DYNAMIC TABLE big" + OPTIONS + "SELECT id, v * 2 AS w, doc FROM src WHERE id > 1",
            "CREATE DYNAMIC TABLE chained" + OPTIONS + "SELECT l.k, t.value::VARCHAR AS tag, l.id FROM latest l,"
                + " LATERAL FLATTEN(input => l.doc:tags) t",
            "CREATE DYNAMIC TABLE grouped" + OPTIONS + "SELECT k, COUNT(*) AS n, SUM(v) AS s FROM src GROUP BY k",
            "CREATE DYNAMIC TABLE joined" + OPTIONS + "SELECT s.id, n.name FROM src s JOIN names n ON n.k = s.k",
            "CREATE DYNAMIC TABLE whole TARGET_LAG = '1 hour' WAREHOUSE = rb_wh REFRESH_MODE = FULL AS SELECT k,"
                + " MAX(id) AS last FROM src GROUP BY k",
            "CREATE DYNAMIC TABLE seen" + OPTIONS + "SELECT k, name FROM seen_view"};
        for (final String create : created) {
            final String answer = engine.say(create);
            assertFalse(answer.startsWith("REFUSED"), answer);
        }
    }

    private static void refreshAll(final RefreshBesideEngine engine) {
        for (final String table : TABLES) {
            final String answer = engine.say("ALTER DYNAMIC TABLE " + table + " REFRESH");
            assertFalse(answer.startsWith("REFUSED"), answer);
        }
    }

    private static void change(final RefreshBesideEngine engine) {
        write(engine, 5, "b");
        write(engine, 6, "c");
        engine.say("UPDATE src SET v = 20 WHERE id = 2");
        engine.say("DELETE FROM src WHERE id = 4");
        engine.say("INSERT INTO names VALUES ('c', 'Cid')");
    }

    private static void assertSame(final RefreshBesideEngine expected, final RefreshBesideEngine actual) {
        for (final String table : TABLES) {
            assertEquals(LoggedRefreshEngines.picture(expected, table), LoggedRefreshEngines.picture(actual, table),
                table);
        }
        assertEquals(LoggedRefreshEngines.history(expected), LoggedRefreshEngines.history(actual));
    }

    /** The statistics, action and inputs of the refreshes, which do not tell when they ran. */
    private static String told(final RefreshBesideEngine engine) {
        return engine.say(RefreshBesideEngine.HISTORY);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRestartBringsBackEveryWayOfRefreshingWithoutRunningAQuery(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        createTables(engine);
        change(engine);
        refreshAll(engine);
        // Nothing new: each keeps its rows.
        refreshAll(engine);
        engine.say("DELETE FROM src WHERE id = 6");
        refreshAll(engine);
        assertEquals(Collections.emptyList(), LoggedRefreshEngines.files(data.resolve("wal-checkpoints")));
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertSame(engine, recovered);
        for (final String table : TABLES) {
            // The CREATE ran it once each time; no refresh after it did.
            assertEquals(0L, recovered.table(table).getQueryReads(), table);
        }
        // The next refreshes are what they are without the restart: their way, their statistics, their inputs.
        refreshAll(engine);
        refreshAll(recovered);
        for (final String table : TABLES) {
            assertEquals("UNCHANGED", recovered.table(table).getLastRefreshPath(), table);
        }
        change(engine);
        change(recovered);
        refreshAll(engine);
        refreshAll(recovered);
        assertEquals(told(engine), told(recovered));
        for (final String table : TABLES) {
            assertEquals(engine.table(table).getLastRefreshPath(), recovered.table(table).getLastRefreshPath(), table);
            assertEquals(engine.table(table).lastRefresh().getRows(), recovered.table(table).lastRefresh().getRows());
            assertEquals(engine.table(table).lastRefresh().getRowIds(),
                recovered.table(table).lastRefresh().getRowIds());
            assertEquals(engine.partitionSizes(table), recovered.partitionSizes(table));
        }
        assertEquals("DELTA", recovered.table("BIG").getLastRefreshPath());
        assertEquals("DELTA", recovered.table("CHAINED").getLastRefreshPath());
        assertSame(recovered, engines.recovered(dir.resolve("crash-0")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theLogHoldsWhatARefreshPublishedAndNotItsStatement(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        engine.say("CREATE DYNAMIC TABLE next" + OPTIONS + "SELECT id FROM latest WHERE id > 0");
        final int before = engines.records(data).size();
        write(engine, 5, "b");
        engine.say("ALTER DYNAMIC TABLE next REFRESH");
        // The table read is refreshed first; each refresh is a record.
        final List<WalRecordType> records = engines.records(data);
        assertEquals(Arrays.asList(WalRecordType.TRANSACTION, WalRecordType.DYNAMIC_TABLE_REFRESH,
            WalRecordType.DYNAMIC_TABLE_REFRESH), records.subList(before, records.size()));
        // A refresh that finds nothing new is a record too: it moves the table's data timestamp and its history.
        engine.say("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals(before + 4, engines.records(data).size());
        // One a block runs goes with the block.
        engine.say("BEGIN ALTER DYNAMIC TABLE latest REFRESH; END");
        final List<WalRecordType> all = engines.records(data);
        assertEquals(WalRecordType.TRANSACTION, all.get(all.size() - 1));
        assertEquals(before + 5, all.size());
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals(engine.say("SELECT * FROM next"), recovered.say("SELECT * FROM next"));
        assertEquals(told(engine), told(recovered));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theSchedulesRefreshIsLoggedAndOwesNoCheckpoint(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        createTables(engine);
        change(engine);
        LoggedRefreshEngines.sweep(engine);
        LoggedRefreshEngines.sweep(engine);
        assertEquals(Collections.emptyList(), LoggedRefreshEngines.files(data.resolve("wal-checkpoints")));
        assertTrue(told(engine).contains("LATEST|SUCCEEDED|INCREMENTAL|SCHEDULED"), told(engine));
        assertTrue(told(engine).contains("LATEST|SUCCEEDED|NO_DATA|SCHEDULED"), told(engine));
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertSame(engine, recovered);
        change(recovered);
        LoggedRefreshEngines.sweep(recovered);
        assertEquals("DELTA", recovered.table("BIG").getLastRefreshPath());
        assertEquals(recovered.say(LATEST + " ORDER BY id"), recovered.say("SELECT * FROM latest ORDER BY id"));
    }

    /** An engine whose statements an application sends one at a time, with nothing served beside them. */
    @Test
    public void anEngineThatServesNoSessionsLogsItsRefreshesAlike() throws Exception {
        data = dir.resolve("data");
        Files.createDirectories(data.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, data.resolve("wal.log").toString());
        final DatabaseEngine engine = new DatabaseEngine(config);
        final String history;
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("USE SCHEMA d.public");
            engine.execute("CREATE TABLE src (a INT)");
            engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH AS SELECT a FROM src");
            engine.execute("INSERT INTO src VALUES (1)");
            engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
            engine.execute("INSERT INTO src VALUES (2)");
            assertEquals(1, engine.getTaskScheduler().refreshDueDynamicTables(Instant.now().plusSeconds(7200)));
            history = String.valueOf(engine.getCatalog().getDynamicTableRefreshHistory().records().get(2).getQueryId());
        } finally {
            engine.shutdown();
        }
        assertEquals(Collections.emptyList(), LoggedRefreshEngines.files(data.resolve("wal-checkpoints")));
        final DatabaseEngine restarted = new DatabaseEngine(config);
        try {
            assertEquals(2, restarted.executeQuery("SELECT * FROM d.public.dt").getRowCount());
            assertEquals(history,
                restarted.getCatalog().getDynamicTableRefreshHistory().records().get(2).getQueryId());
        } finally {
            restarted.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theSchedulesRefreshesCountTowardsTheCheckpointInterval(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites, "durability.checkpointInterval", "12");
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        assertEquals(Collections.emptyList(), LoggedRefreshEngines.files(data.resolve("wal-checkpoints")));
        for (int i = 0; i < 3; i++) {
            LoggedRefreshEngines.sweep(engine);
        }
        assertEquals(Collections.singletonList("cp-1"), LoggedRefreshEngines.files(data.resolve("wal-checkpoints")));
        assertEquals(told(engine), told(engines.recovered(data)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamOnTheTableHoldsTheSameChangesAfterARestart(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        createTables(engine);
        engine.say("CREATE STREAM of_latest ON DYNAMIC TABLE latest");
        engine.say("CREATE STREAM of_chained ON DYNAMIC TABLE chained");
        engine.say("CREATE STREAM of_grouped ON DYNAMIC TABLE grouped");
        engine.say("CREATE TABLE taken (id INT, action VARCHAR)");
        change(engine);
        refreshAll(engine);
        engine.say("INSERT INTO taken SELECT id, METADATA$ACTION FROM of_latest");
        engine.say("UPDATE src SET v = 30 WHERE id = 5");
        write(engine, 7, "e");
        refreshAll(engine);
        final RefreshBesideEngine recovered = engines.recovered(data);
        for (final String stream : new String[] {"of_latest", "of_chained", "of_grouped"}) {
            final String read = "SELECT * FROM " + stream + " ORDER BY METADATA$ROW_ID, METADATA$ACTION";
            final String pending = engine.say(read);
            assertFalse(pending.isEmpty(), stream);
            assertEquals(pending, recovered.say(read), stream);
        }
        final String taken = "SELECT * FROM taken ORDER BY ALL";
        assertEquals(engine.say(taken), recovered.say(taken));
        // And after the next refresh, which follows the change of the input on both.
        for (final RefreshBesideEngine one : Arrays.asList(engine, recovered)) {
            one.say("DELETE FROM src WHERE id = 5");
            refreshAll(one);
        }
        for (final String stream : new String[] {"of_latest", "of_chained", "of_grouped"}) {
            final String read = "SELECT * FROM " + stream + " ORDER BY METADATA$ROW_ID, METADATA$ACTION";
            assertEquals(engine.say(read), recovered.say(read), stream);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamRestoredWithPendingChangesTellsTheNextRefreshsApartFromThem(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        engine.say("CREATE STREAM of_latest ON DYNAMIC TABLE latest");
        write(engine, 5, "b");
        write(engine, 6, "c");
        engine.say("ALTER DYNAMIC TABLE latest REFRESH");
        engine.concurrent().getEngine().checkpoint();
        final RefreshBesideEngine recovered = engines.recovered(data);
        final String read = "SELECT id, METADATA$ACTION, METADATA$ISUPDATE, METADATA$ROW_ID FROM of_latest"
            + " ORDER BY id, METADATA$ACTION";
        for (final RefreshBesideEngine one : Arrays.asList(engine, recovered)) {
            write(one, 7, "e");
            one.say("DELETE FROM src WHERE id = 4");
            one.say("ALTER DYNAMIC TABLE latest REFRESH");
        }
        assertEquals("3|DELETE ;; 4|DELETE ;; 5|INSERT ;; 6|INSERT ;; 7|INSERT", recovered.say("SELECT id,"
            + " METADATA$ACTION FROM of_latest ORDER BY id, METADATA$ACTION"));
        assertEquals(engine.say(read), recovered.say(read));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aPointInTimeReadsTheRefreshItReadBeforeTheRestart(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        final StringBuilder points = new StringBuilder();
        final String[] kinds = {"BEFORE", "AT"};
        final String[] ids = new String[9];
        for (int i = 0; i < 3; i++) {
            write(engine, 10 + i, "k" + i);
            ids[i * 3] = engine.say("SELECT LAST_QUERY_ID()");
            engine.say("ALTER DYNAMIC TABLE latest REFRESH");
            ids[i * 3 + 1] = engine.say("SELECT LAST_QUERY_ID()");
            engine.say("SELECT COUNT(*) FROM latest");
            ids[i * 3 + 2] = engine.say("SELECT LAST_QUERY_ID()");
        }
        final RefreshBesideEngine recovered = engines.recovered(data);
        for (final String id : ids) {
            for (final String kind : kinds) {
                final String read = "SELECT COUNT(*) FROM latest " + kind + "(STATEMENT => '" + id + "')";
                assertEquals(engine.say(read), recovered.say(read), read);
                points.append(engine.say(read)).append(' ');
            }
        }
        // A refresh's own statement is a point before what it brought, as AT and as BEFORE.
        assertEquals("3 3 3 3 4 4 4 4 4 4 5 5 5 5 5 5 6 6 ", points.toString());
        final long between = engine.table("LATEST").getRefreshes().get(2).getMillis();
        final String at = "SELECT COUNT(*) FROM latest AT(TIMESTAMP => TO_TIMESTAMP_LTZ(" + between + ", 3))";
        assertEquals("5", engine.say(at));
        assertEquals("5", recovered.say(at));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshOfTheScheduleIsAPointToo(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        write(engine, 10, "x");
        LoggedRefreshEngines.sweep(engine);
        final String id = engine.say("SELECT query_id FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY()) WHERE query_text"
            + " LIKE 'ALTER DYNAMIC TABLE%REFRESH' ORDER BY start_time DESC LIMIT 1");
        engine.say("SELECT COUNT(*) FROM latest");
        final String after = engine.say("SELECT LAST_QUERY_ID()");
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals("3", engine.say("SELECT COUNT(*) FROM latest BEFORE(STATEMENT => '" + id + "')"));
        assertEquals("3", recovered.say("SELECT COUNT(*) FROM latest BEFORE(STATEMENT => '" + id + "')"));
        assertEquals("4", recovered.say("SELECT COUNT(*) FROM latest AT(STATEMENT => '" + after + "')"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshThatFailedStaysInTheHistoryAndItsTableKeepsItsRows(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE halves" + OPTIONS + "SELECT id, 10 / (id - 9) AS h FROM src");
        write(engine, 9, "z");
        final String refused = engine.say("ALTER DYNAMIC TABLE halves REFRESH");
        assertTrue(refused.startsWith("REFUSED"), refused);
        LoggedRefreshEngines.sweep(engine);
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals(LoggedRefreshEngines.history(engine), LoggedRefreshEngines.history(recovered));
        assertEquals("HALVES|FAILED|MANUAL ;; HALVES|FAILED|SCHEDULED", recovered.say("SELECT name, state,"
            + " refresh_trigger FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY()) WHERE state = 'FAILED'"
            + " ORDER BY refresh_start_time"));
        assertEquals(LoggedRefreshEngines.picture(engine, "HALVES"), LoggedRefreshEngines.picture(recovered,
            "HALVES"));
        recovered.say("DELETE FROM src WHERE id = 9");
        assertEquals("RB_DB.PUBLIC.HALVES|No new data|0", RefreshBesideEngine.withoutDataTimestamp(recovered.say(
            "ALTER DYNAMIC TABLE halves REFRESH")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aReplacedInputReinitializesTheTableOnceWhetherTheEngineRestartedOrNot(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        engine.say("CREATE OR REPLACE TABLE src (id INT, k VARCHAR, v NUMBER(10,2), doc OBJECT)");
        write(engine, 7, "r");
        // The table that took the input's place tracks no changes: the refresh fails, and asks for the next one to
        // reinitialize the table.
        final String refused = engine.say("ALTER DYNAMIC TABLE latest REFRESH");
        assertTrue(refused.startsWith("REFUSED"), refused);
        final RefreshBesideEngine failed = engines.recovered(data);
        assertTrue(failed.table("LATEST").isReinitRequested());
        assertEquals(LoggedRefreshEngines.history(engine), LoggedRefreshEngines.history(failed));
        for (final RefreshBesideEngine one : Arrays.asList(engine, failed)) {
            one.say("ALTER TABLE src SET CHANGE_TRACKING = TRUE");
            one.say("ALTER DYNAMIC TABLE latest REFRESH");
            assertEquals("7", one.say("SELECT id FROM latest"));
        }
        assertEquals(told(engine), told(failed));
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals(LoggedRefreshEngines.picture(engine, "LATEST"), LoggedRefreshEngines.picture(recovered,
            "LATEST"));
        write(recovered, 8, "r");
        recovered.say("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("8", recovered.say("SELECT id FROM latest"));
        assertEquals("DELTA", recovered.table("LATEST").getLastRefreshPath());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementOfATransactionOpenAcrossARefreshReplaysOnTheSideOfItItRanOn(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        engine.say("CREATE TABLE copied (step VARCHAR, id INT)");
        engine.sayOther("BEGIN");
        engine.sayOther("INSERT INTO copied SELECT 'before', id FROM latest");
        write(engine, 5, "a");
        engine.say("ALTER DYNAMIC TABLE latest REFRESH");
        engine.sayOther("INSERT INTO copied SELECT 'after', id FROM latest");
        engine.sayOther("COMMIT");
        final String read = "SELECT * FROM copied ORDER BY ALL";
        assertEquals("after|3 ;; after|4 ;; after|5 ;; before|2 ;; before|3 ;; before|4", engine.say(read));
        assertEquals(engine.say(read), engines.recovered(data).say(read));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableRenamedMovedAndSwappedBetweenItsRefreshesComesBack(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        engine.say("CREATE DYNAMIC TABLE other" + OPTIONS + "SELECT id, k, v, doc FROM src WHERE id = 1");
        write(engine, 5, "a");
        engine.say("ALTER DYNAMIC TABLE latest REFRESH");
        engine.say("ALTER DYNAMIC TABLE latest SWAP WITH other");
        write(engine, 6, "a");
        engine.say("ALTER DYNAMIC TABLE latest REFRESH");
        engine.say("ALTER DYNAMIC TABLE other REFRESH");
        engine.say("CREATE SCHEMA aside");
        engine.say("ALTER DYNAMIC TABLE rb_db.public.other RENAME TO rb_db.aside.other");
        engine.say("ALTER DYNAMIC TABLE rb_db.aside.other REFRESH");
        engine.say("USE SCHEMA rb_db.public");
        assertEquals("Statement executed successfully.", engine.say(
            "ALTER DYNAMIC TABLE rb_db.aside.other RENAME TO rb_db.public.other"));
        write(engine, 7, "a");
        engine.say("ALTER DYNAMIC TABLE other REFRESH");
        final RefreshBesideEngine recovered = engines.recovered(data);
        for (final String table : new String[] {"LATEST", "OTHER"}) {
            assertEquals(LoggedRefreshEngines.picture(engine, table), LoggedRefreshEngines.picture(recovered, table));
        }
        assertEquals("3 ;; 4 ;; 7", recovered.say("SELECT id FROM other ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshOfManyRowsHasThemInAFileThatACheckpointLetsGo(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE big" + OPTIONS + "SELECT id, k, doc FROM src WHERE id > 1");
        engine.say("INSERT INTO src SELECT 100 + SEQ4(), 'm' || SEQ4(), 1, OBJECT_CONSTRUCT('text', REPEAT('x', 200),"
            + " 'n', SEQ4()) FROM TABLE(GENERATOR(ROWCOUNT => 3000))");
        engine.say("ALTER DYNAMIC TABLE big REFRESH");
        final Path files = data.resolve("wal-refreshes");
        assertEquals(1, LoggedRefreshEngines.files(files).size());
        assertTrue(LoggedRefreshEngines.files(files).get(0).endsWith(".rows"));
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals(LoggedRefreshEngines.picture(engine, "BIG"), LoggedRefreshEngines.picture(recovered, "BIG"));
        engine.concurrent().getEngine().checkpoint();
        assertEquals(Collections.emptyList(), LoggedRefreshEngines.files(files));
        write(engine, 5, "a");
        engine.say("ALTER DYNAMIC TABLE big REFRESH");
        // The table came from the checkpoint; the refresh after it from the log.
        final RefreshBesideEngine again = engines.recovered(data);
        assertEquals(LoggedRefreshEngines.picture(engine, "BIG"), LoggedRefreshEngines.picture(again, "BIG"));
        assertEquals("3004", again.say("SELECT COUNT(*) FROM big"));
        write(again, 6, "a");
        again.say("ALTER DYNAMIC TABLE big REFRESH");
        assertEquals("DELTA", again.table("BIG").getLastRefreshPath());
        assertEquals("3005", again.say("SELECT COUNT(*) FROM big"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshWhoseFileIsGoneIsListedAndTheNextOneReadsTheWholeQuery(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE big" + OPTIONS + "SELECT id, k, doc FROM src WHERE id > 1");
        engine.say("INSERT INTO src SELECT 100 + SEQ4(), 'm' || SEQ4(), 1, OBJECT_CONSTRUCT('text', REPEAT('x', 200),"
            + " 'n', SEQ4()) FROM TABLE(GENERATOR(ROWCOUNT => 3000))");
        engine.say("ALTER DYNAMIC TABLE big REFRESH");
        final Path crash = engines.crash(data);
        final Path file = crash.resolve("wal-refreshes").resolve(LoggedRefreshEngines.files(
            crash.resolve("wal-refreshes")).get(0));
        Files.move(file, dir.resolve("aside"));
        final RefreshBesideEngine recovered = engines.on(crash, true);
        final List<WalReplayFailure> failures = recovered.concurrent().getEngine().getWalReplayFailures();
        assertEquals(1, failures.size());
        assertTrue(failures.get(0).toString().contains("ALTER DYNAMIC TABLE RB_DB.PUBLIC.BIG REFRESH"),
            failures.toString());
        // The rows the refresh before left, and a next refresh that reads its query.
        assertEquals("3", recovered.say("SELECT COUNT(*) FROM big"));
        recovered.say("ALTER DYNAMIC TABLE big REFRESH");
        assertEquals("3003", recovered.say("SELECT COUNT(*) FROM big"));
        assertTrue(recovered.table("BIG").getLastRefreshPath().startsWith("FULL: "),
            recovered.table("BIG").getLastRefreshPath());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRecordTornAnywhereLeavesTheRefreshBeforeIt(final boolean parallelWrites) throws IOException {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        write(engine, 5, "a");
        engine.say("ALTER DYNAMIC TABLE latest REFRESH");
        write(engine, 6, "a");
        final long whole = Files.size(data.resolve("wal.log"));
        final String before = LoggedRefreshEngines.picture(engine, "LATEST");
        final String history = LoggedRefreshEngines.history(engine);
        engine.say("ALTER DYNAMIC TABLE latest REFRESH");
        final long end = Files.size(data.resolve("wal.log"));
        final long[] cuts = {whole + 1, whole + 6, whole + 40, (whole + end) / 2, end - 1};
        for (final long cut : cuts) {
            final Path crash = engines.crash(data);
            final byte[] log = Files.readAllBytes(crash.resolve("wal.log"));
            Files.write(crash.resolve("wal.log"), Arrays.copyOf(log, (int) cut));
            final RefreshBesideEngine recovered = engines.on(crash, true);
            assertEquals(Collections.emptyList(), recovered.concurrent().getEngine().getWalReplayFailures());
            assertEquals(before, LoggedRefreshEngines.picture(recovered, "LATEST"));
            assertEquals(history, LoggedRefreshEngines.history(recovered));
            // The next refresh finds the row the lost one brought, and is logged behind the last whole record.
            recovered.say("ALTER DYNAMIC TABLE latest REFRESH");
            assertEquals("DELTA", recovered.table("LATEST").getLastRefreshPath());
            assertEquals("3 ;; 4 ;; 6", engines.recovered(crash).say("SELECT id FROM latest ORDER BY id"));
        }
    }
}
