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
import dev.frostlake.features.RefreshBesideEngine;
import dev.frostlake.task.TaskScheduler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where an engine with a write-ahead log ends around a refresh of a dynamic table that computes with the engine let
 * go: before the refresh is published a restart gives the table as the refresh before left it, after it the refresh -
 * which is of its look, so that the rows written while it computed are the next refresh's after the restart as they
 * are without one. Where the log cannot tell a restart what the refresh read, the next refresh reads the whole query.
 */
public class DynamicTableRefreshLogCrashTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = rb_wh REFRESH_MODE = INCREMENTAL AS ";
    private static final String REFRESH = "ALTER DYNAMIC TABLE latest REFRESH";
    private static final String IDS = "SELECT id FROM latest ORDER BY id";

    @TempDir
    Path dir;

    private LoggedRefreshEngines engines;
    private Path data;

    @BeforeEach
    public void setUp() {
        RefreshBesideEngine.assumeRefreshesAreNotAllChecked();
        data = dir.resolve("data");
    }

    @AfterEach
    public void tearDown() {
        if (engines != null) {
            engines.shutdown();
        }
    }

    private RefreshBesideEngine start(final boolean parallelWrites) {
        engines = new LoggedRefreshEngines(dir, parallelWrites);
        final RefreshBesideEngine engine = engines.on(data, true);
        engine.say("CREATE TABLE src (id INT, k VARCHAR, v INT)");
        engine.say("INSERT INTO src VALUES (1, 'a', 10), (2, 'a', 20), (3, 'b', 30)");
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT id, k, v FROM src QUALIFY 1 = ROW_NUMBER() OVER"
            + " (PARTITION BY k ORDER BY id DESC)");
        engine.say("INSERT INTO src VALUES (4, 'b', 40)");
        return engine;
    }

    /** Runs a task as its schedule does. */
    private static void runTask(final RefreshBesideEngine engine, final String name) {
        final DatabaseEngine served = engine.concurrent().getEngine();
        served.getTaskScheduler().executeTaskNow(TaskScheduler.schedulerKey("RB_DB", "PUBLIC", name),
            served.getCatalog().getDatabase("RB_DB").getSchema("PUBLIC").getTask(name));
    }

    private static String path(final RefreshBesideEngine engine) {
        return engine.table("LATEST").getLastRefreshPath();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theRowsWrittenWhileARefreshComputedAreTheNextRefreshsAfterARestart(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        assertEquals(Arrays.asList("RB_DB.PUBLIC.LATEST|{\"insertedRows\":1,\"copiedRows\":1,\"deletedRows\":1}|1",
            "1", "1|0", "1"), engine.refresh("latest", "LATEST", "INSERT INTO src VALUES (5, 'c', 50)",
            "UPDATE src SET k = 'd' WHERE id = 2", "DELETE FROM src WHERE id = 4"));
        assertEquals("2 ;; 4", engine.say(IDS));
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals("2 ;; 4", recovered.say(IDS));
        assertEquals(LoggedRefreshEngines.picture(engine, "LATEST"), LoggedRefreshEngines.picture(recovered,
            "LATEST"));
        for (final RefreshBesideEngine one : Arrays.asList(engine, recovered)) {
            one.say(REFRESH);
            assertEquals("1 ;; 2 ;; 3 ;; 5", one.say(IDS));
            assertEquals("DELTA", path(one));
        }
        assertEquals(engine.say(RefreshBesideEngine.HISTORY), recovered.say(RefreshBesideEngine.HISTORY));
        assertEquals("1 ;; 2 ;; 3 ;; 5", engines.recovered(data).say(IDS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anEngineThatEndsWhileARefreshComputesComesBackWithTheRefreshBefore(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        final String before = LoggedRefreshEngines.picture(engine, "LATEST");
        final AtomicReference<Path> crash = new AtomicReference<Path>();
        engine.watch().during("LATEST", new Runnable() {
            @Override
            public void run() {
                crash.set(engines.crash(data));
            }
        });
        engine.say(REFRESH);
        engine.watch().finish();
        assertEquals("2 ;; 4", engine.say(IDS));
        final RefreshBesideEngine recovered = engines.on(crash.get(), true);
        assertEquals(before, LoggedRefreshEngines.picture(recovered, "LATEST"));
        assertEquals("", LoggedRefreshEngines.history(recovered));
        recovered.say(REFRESH);
        assertEquals("2 ;; 4", recovered.say(IDS));
        assertEquals("DELTA", path(recovered));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshWrittenOutAndNotLoggedLeavesNothing(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("INSERT INTO src SELECT 100 + SEQ4(), REPEAT('k', 60) || SEQ4(), 1"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 3000))");
        final AtomicReference<Path> crash = new AtomicReference<Path>();
        engine.concurrent().getEngine().getExecutor().listenToRefreshesBeside(new PublishingWatch() {
            @Override
            void beforePublication() {
                crash.set(engines.crash(data));
            }
        });
        engine.say(REFRESH);
        assertEquals("3002", engine.say("SELECT COUNT(*) FROM latest"));
        final List<String> left = LoggedRefreshEngines.files(crash.get().resolve("wal-refreshes"));
        assertEquals(1, left.size());
        assertTrue(left.get(0).endsWith(".tmp"), left.toString());
        final RefreshBesideEngine recovered = engines.on(crash.get(), true);
        assertEquals(Collections.emptyList(), recovered.concurrent().getEngine().getWalReplayFailures());
        assertEquals("2 ;; 3", recovered.say(IDS));
        assertEquals(Collections.emptyList(), LoggedRefreshEngines.files(crash.get().resolve("wal-refreshes")));
        recovered.say(REFRESH);
        assertEquals("3002", recovered.say("SELECT COUNT(*) FROM latest"));
        assertEquals("DELTA", path(recovered));
    }

    /** A refresh by the whole query of many rows: the query answers holding the engine, the rows are written out not. */
    private static final String GROUPS = "CREATE DYNAMIC TABLE groups TARGET_LAG = '1 hour' WAREHOUSE = rb_wh"
        + " REFRESH_MODE = FULL AS SELECT k, COUNT(*) AS n FROM src GROUP BY k";
    private static final String MANY = "INSERT INTO src SELECT 100 + SEQ4(), 'g' || SEQ4(), 1"
        + " FROM TABLE(GENERATOR(ROWCOUNT => 3000))";
    private static final String COUNTS = "SELECT COUNT(*), SUM(n) FROM groups";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aWholeQuerysRowsAreWrittenOutWithTheEngineLetGo(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say(GROUPS);
        engine.say(MANY);
        assertEquals(Arrays.asList("RB_DB.PUBLIC.GROUPS|{\"insertedRows\":3002,\"copiedRows\":0,\"deletedRows\":2}|1",
            "2|4", "1"), engine.refresh("groups", "GROUPS", COUNTS, "INSERT INTO src VALUES (5, 'c', 50)"));
        assertEquals(Arrays.asList("computing GROUPS", "published GROUPS"), engine.watch().events());
        // The row that came while they were written is the next refresh's, here and after a restart.
        final RefreshBesideEngine recovered = engines.recovered(data);
        for (final RefreshBesideEngine one : Arrays.asList(engine, recovered)) {
            assertEquals("3002|3004", one.say(COUNTS));
            one.say("ALTER DYNAMIC TABLE groups REFRESH");
            assertEquals("3003|3005", one.say(COUNTS));
        }
        assertEquals(engine.say(RefreshBesideEngine.HISTORY), recovered.say(RefreshBesideEngine.HISTORY));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aWholeQuerysRowsAreDroppedWhereWhatItReadWasReplacedMeanwhile(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say(GROUPS);
        engine.say(MANY);
        final List<String> answers = engine.refresh("groups", "GROUPS", "CREATE OR REPLACE TABLE src (id INT,"
            + " k VARCHAR, v INT) CHANGE_TRACKING = TRUE", "INSERT INTO src VALUES (5, 'c', 50)");
        assertEquals("RB_DB.PUBLIC.GROUPS|{\"insertedRows\":1,\"copiedRows\":0,\"deletedRows\":2}|1",
            answers.get(0));
        assertEquals(Arrays.asList("computing GROUPS", "discarded GROUPS: a table the query reads was replaced"),
            engine.watch().events());
        assertEquals("1|1", engine.say(COUNTS));
        assertEquals("1|1", engines.recovered(data).say(COUNTS));
        assertEquals(engine.say(RefreshBesideEngine.HISTORY), engines.recovered(data).say(
            RefreshBesideEngine.HISTORY));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableDroppedWhileAWholeQuerysRowsAreWrittenOutIsRefused(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say(GROUPS);
        engine.say(MANY);
        final String refused = engine.refresh("groups", "GROUPS", "DROP DYNAMIC TABLE groups").get(0);
        assertTrue(refused.startsWith("REFUSED"), refused);
        assertEquals(Collections.emptyList(), LoggedRefreshEngines.files(data.resolve("wal-refreshes")));
        assertEquals(engine.say("SHOW DYNAMIC TABLES LIKE 'groups'"),
            engines.recovered(data).say("SHOW DYNAMIC TABLES LIKE 'groups'"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aDiscardedComputationLeavesNoFile(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("INSERT INTO src SELECT 100 + SEQ4(), REPEAT('k', 60) || SEQ4(), 1"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 3000))");
        engine.refresh("latest", "LATEST", "ALTER TABLE src ADD COLUMN more INT");
        assertTrue(engine.watch().events().contains(
            "discarded LATEST: a definition the query reads changed"), engine.watch().events().toString());
        final List<String> files = LoggedRefreshEngines.files(data.resolve("wal-refreshes"));
        assertEquals(1, files.size());
        assertTrue(files.get(0).endsWith(".rows"), files.toString());
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals("3002", recovered.say("SELECT COUNT(*) FROM latest"));
        assertEquals(LoggedRefreshEngines.picture(engine, "LATEST"), LoggedRefreshEngines.picture(recovered,
            "LATEST"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCheckpointBetweenTheLookAndThePublicationHidesWhatTheRefreshRead(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.watch().during("LATEST", new Runnable() {
            @Override
            public void run() {
                engine.sayOther("INSERT INTO src VALUES (5, 'c', 50)");
                engine.concurrent().getEngine().checkpoint();
            }
        });
        engine.say(REFRESH);
        engine.watch().finish();
        assertEquals(Collections.singletonList("cp-1"),
            LoggedRefreshEngines.checkpoints(data));
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals("2 ;; 4", recovered.say(IDS));
        assertEquals(LoggedRefreshEngines.history(engine), LoggedRefreshEngines.history(recovered));
        // The checkpoint holds the input with the row that came after the look: only the whole query tells that the
        // table does not hold it.
        recovered.say(REFRESH);
        assertEquals("2 ;; 4 ;; 5", recovered.say(IDS));
        assertTrue(path(recovered).startsWith("FULL: "), path(recovered));
        recovered.say("INSERT INTO src VALUES (6, 'c', 60)");
        recovered.say(REFRESH);
        assertEquals("2 ;; 4 ;; 6", recovered.say(IDS));
        assertEquals("DELTA", path(recovered));
        assertEquals("2 ;; 4 ;; 6", engines.recovered(dir.resolve("crash-0")).say(IDS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void refreshesAfterACheckpointAreFollowedAfterTheRestart(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say(REFRESH);
        engine.concurrent().getEngine().checkpoint();
        engine.say("INSERT INTO src VALUES (5, 'c', 50)");
        engine.say(REFRESH);
        engine.say(REFRESH);
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals(LoggedRefreshEngines.picture(engine, "LATEST"), LoggedRefreshEngines.picture(recovered,
            "LATEST"));
        recovered.say("INSERT INTO src VALUES (6, 'c', 60)");
        recovered.say(REFRESH);
        assertEquals("DELTA", path(recovered));
        assertEquals("2 ;; 4 ;; 6", recovered.say(IDS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshOverWorkTheLogDoesNotHoldYetIsFollowedByTheWholeQuery(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE TABLE held (n INT)");
        // While another session's transaction holds statements the log has not, the checkpoint owed by a block that
        // failed after one of its statements committed waits: the log, which keeps such a block whole or not at all,
        // does not hold what it wrote, and the refresh reads it.
        engine.sayOther("BEGIN");
        engine.sayOther("INSERT INTO held VALUES (1)");
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.concurrent().getEngine().execute("BEGIN UPDATE rb_db.public.src SET k = 'z' WHERE id = 4;"
                    + " SELECT 1/0; END");
            }
        });
        assertEquals(Collections.emptyList(), LoggedRefreshEngines.checkpoints(data));
        engine.say(REFRESH);
        assertEquals("b ;; z ;; a", engine.say("SELECT k FROM latest ORDER BY id = 2, id"));
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals("b", recovered.say("SELECT k FROM src WHERE id = 4"));
        recovered.say(REFRESH);
        assertEquals("a ;; b", recovered.say("SELECT k FROM latest ORDER BY k"));
        assertTrue(path(recovered).startsWith("FULL: "), path(recovered));
    }

    /**
     * What a crash leaves of the engine's log without the record of one statement: a replay that comes to another
     * state than the engine was in when its refreshes looked.
     */
    private Path crashWithout(final String statement) throws IOException {
        return crashWith(statement, null);
    }

    /** What a crash leaves, the record of one statement replaced by another statement's, or left out for null. */
    private Path crashWith(final String statement, final String instead) throws IOException {
        final Path crash = engines.crash(data);
        final WriteAheadLog whole = new WriteAheadLog(crash.resolve("wal.log"));
        final List<WalRecord> records = whole.readAll();
        whole.close();
        Files.move(crash.resolve("wal.log"), crash.resolve("whole.log"));
        final WriteAheadLog less = new WriteAheadLog(crash.resolve("wal.log"));
        int left = 0;
        for (final WalRecord record : records) {
            if (record.getType() == WalRecordType.DYNAMIC_TABLE_REFRESH) {
                less.appendDynamicTableRefresh(record.getRefresh());
            } else if (record.getStatements().contains(statement)) {
                left++;
                if (instead != null) {
                    less.appendTransaction(Collections.singletonList(instead), Collections.singletonList(
                        record.getStatementInstant(0)), Collections.singletonList(record.getStatementContext(0)));
                }
            } else {
                less.appendTransaction(record.getStatements(), Collections.singletonList(
                    record.getStatementInstant(0)), Collections.singletonList(record.getStatementContext(0)));
            }
        }
        less.close();
        assertEquals(1, left, "the record left out");
        return crash;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anInputTheReplayHoldsWithOtherRowsIsReadWhole(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        final String update = "UPDATE src SET k = 'z' WHERE id = 4";
        engine.say(update);
        engine.say(REFRESH);
        assertEquals("2|a ;; 3|b ;; 4|z", engine.say("SELECT id, k FROM latest ORDER BY id"));
        // As many rows, with the same identities: only the rows themselves tell.
        final RefreshBesideEngine recovered = engines.on(crashWithout(update), true);
        assertEquals("2|a ;; 3|b ;; 4|z", recovered.say("SELECT id, k FROM latest ORDER BY id"));
        recovered.say(REFRESH);
        assertTrue(path(recovered).startsWith("FULL: "), path(recovered));
        assertEquals("2|a ;; 4|b", recovered.say("SELECT id, k FROM latest ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aReplayThatStoredFewerRowsThanTheEngineIsNotTrusted(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE TABLE unrelated (n INT)");
        final String insert = "INSERT INTO unrelated VALUES (1)";
        engine.say(insert);
        engine.say(REFRESH);
        // The input is the same; that the replay stored one row less anywhere is enough to read it whole.
        final RefreshBesideEngine recovered = engines.on(crashWithout(insert), true);
        recovered.say("INSERT INTO src VALUES (5, 'c', 50)");
        recovered.say(REFRESH);
        assertTrue(path(recovered).startsWith("FULL: "), path(recovered));
        assertEquals("2 ;; 4 ;; 5", recovered.say(IDS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void rowsAreKnownByNoIdentityWhereTheReplayStoredFewerRowsByThePublication(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE DYNAMIC TABLE few" + OPTIONS + "SELECT id, v FROM src WHERE id > 1");
        engine.say("INSERT INTO src VALUES (5, 'c', 50)");
        engine.say("CREATE TABLE unrelated (n INT)");
        // Written after the refresh looked and before it is published: the look alone does not tell.
        final String between = "INSERT INTO unrelated VALUES (1)";
        engine.refresh("few", "FEW", between);
        assertTrue(engine.table("FEW").lastRefresh().hasRowIds());
        assertTrue(engines.recovered(data).table("FEW").lastRefresh().hasRowIds());
        final RefreshBesideEngine recovered = engines.on(crashWith(between,
            "INSERT INTO unrelated SELECT 1 FROM unrelated WHERE n = 7"), true);
        assertEquals(Collections.emptyList(), recovered.concurrent().getEngine().getWalReplayFailures());
        assertEquals(false, recovered.table("FEW").lastRefresh().hasRowIds());
        final String read = "SELECT * FROM few ORDER BY id";
        assertEquals("2|20 ;; 3|30 ;; 4|40 ;; 5|50", recovered.say(read));
        // The next refresh that reads something reads the whole query, and the rows have identities again.
        recovered.say("INSERT INTO src VALUES (6, 'c', 60)");
        recovered.say("ALTER DYNAMIC TABLE few REFRESH");
        assertEquals("FULL: the table's rows are not known by an identity as the query's answer would be",
            recovered.table("FEW").getLastRefreshPath());
        assertEquals("2|20 ;; 3|30 ;; 4|40 ;; 5|50 ;; 6|60", recovered.say(read));
        assertTrue(recovered.table("FEW").lastRefresh().hasRowIds());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshATasksBodyOrABlockRunsComesBackOnce(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE TASK refreshes SCHEDULE = '60 MINUTE' AS " + REFRESH);
        runTask(engine, "REFRESHES");
        assertEquals("2 ;; 4", engines.recovered(data).say(IDS));
        engine.say("INSERT INTO src VALUES (5, 'c', 50)");
        engine.say("BEGIN " + REFRESH + "; INSERT INTO src VALUES (6, 'c', 60); " + REFRESH + "; END");
        engine.say("INSERT INTO src VALUES (7, 'e', 60)");
        engine.say(REFRESH);
        final RefreshBesideEngine recovered = engines.recovered(data);
        assertEquals("2 ;; 4 ;; 6 ;; 7", recovered.say(IDS));
        assertEquals(engine.say(RefreshBesideEngine.HISTORY), recovered.say(RefreshBesideEngine.HISTORY));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshTheLogDoesNotTakeIsRefusedAndNoRestartHasIt(final boolean parallelWrites) throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        breakTheLog(engine.concurrent().getEngine());
        assertEquals("REFUSED WAL append failed: Stream Closed; its work is applied and not on the disk: a restart loses it"
            + " unless a checkpoint is written before", engine.say(REFRESH));
        // Nothing is written on top of work a restart does not bring back.
        final String next = engine.say("INSERT INTO src VALUES (9, 'q', 1)");
        assertTrue(next.startsWith("REFUSED The write-ahead log could not record work already applied"), next);
        assertEquals("2 ;; 3", engines.recovered(data).say(IDS));
    }

    /** Makes every later append of the engine's log fail, as a disk that refuses writes would. */
    private static void breakTheLog(final DatabaseEngine engine) throws ReflectiveOperationException, IOException {
        final Field walField = DatabaseEngine.class.getDeclaredField("wal");
        walField.setAccessible(true);
        final Field fileOutField = WriteAheadLog.class.getDeclaredField("fileOut");
        fileOutField.setAccessible(true);
        ((FileOutputStream) fileOutField.get(walField.get(engine))).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void valuesARefreshDrewAreNotDrawnAgain(final boolean parallelWrites) {
        final RefreshBesideEngine engine = start(parallelWrites);
        engine.say("CREATE SEQUENCE numbers");
        final String created = engine.say("CREATE DYNAMIC TABLE numbered TARGET_LAG = '1 hour' WAREHOUSE = rb_wh"
            + " REFRESH_MODE = FULL AS SELECT id, numbers.NEXTVAL AS n FROM src");
        assertTrue(!created.startsWith("REFUSED"), created);
        engine.say("INSERT INTO src VALUES (5, 'c', 50)");
        LoggedRefreshEngines.sweep(engine);
        engine.say("INSERT INTO src VALUES (6, 'c', 50)");
        engine.say("ALTER DYNAMIC TABLE numbered REFRESH");
        final RefreshBesideEngine recovered = engines.recovered(data);
        final String read = "SELECT id, n FROM numbered ORDER BY id";
        assertEquals(engine.say(read), recovered.say(read));
        assertEquals(engine.say("SELECT numbers.NEXTVAL"), recovered.say("SELECT numbers.NEXTVAL"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshThatCallsAHandlerOwesNoCheckpointAndIsNotRunAgain(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = start(parallelWrites);
        final String made = engine.say("""
            CREATE FUNCTION stamped(n INT) RETURNS VARCHAR LANGUAGE JAVA HANDLER = 'S.stamp' AS $$
            class S { public static String stamp(int n) { return n + "-" + System.nanoTime(); } }
            $$""");
        assertTrue(!made.startsWith("REFUSED"), made);
        engine.say("CREATE DYNAMIC TABLE marks TARGET_LAG = '1 hour' WAREHOUSE = rb_wh REFRESH_MODE = FULL"
            + " AS SELECT id, stamped(id) AS s FROM src");
        engine.concurrent().getEngine().checkpoint();
        final List<String> checkpoints = LoggedRefreshEngines.checkpoints(data);
        engine.say("INSERT INTO src VALUES (5, 'c', 50)");
        engine.say("ALTER DYNAMIC TABLE marks REFRESH");
        engine.say("INSERT INTO src VALUES (6, 'c', 60)");
        LoggedRefreshEngines.sweep(engine);
        assertEquals(checkpoints, LoggedRefreshEngines.checkpoints(data));
        final String read = "SELECT id, s FROM marks ORDER BY id";
        assertEquals(engine.say(read), engines.recovered(data).say(read));
    }
}
