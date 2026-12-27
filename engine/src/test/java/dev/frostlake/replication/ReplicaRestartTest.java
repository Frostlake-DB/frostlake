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


package dev.frostlake.replication;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.persistence.ReplicaRefreshFiles;
import dev.frostlake.persistence.WriteAheadLog;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a refresh gave a secondary database is there after its engine starts again: from a saved snapshot as an
 * ordinary database's content is, and from the write-ahead log, which keeps the applied copy itself, so that the
 * restart asks the primary's account for nothing and the statements logged around a refresh find the content they
 * first ran over.
 */
public class ReplicaRestartTest {

    private Path dir;
    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("replica_restart_");
        // Made first: a data directory that holds anything else before its engine starts reads as a former version's.
        Files.createDirectories(dir.resolve("stages"));
    }

    @AfterEach
    public void tearDown() {
        if (primary != null) {
            primary.close();
        }
        if (secondary != null) {
            secondary.close();
        }
        deleteRecursively(dir.toFile());
    }

    private static void deleteRecursively(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    private Properties logged() {
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return settings;
    }

    private Properties saved() {
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dir.toString());
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        return settings;
    }

    private void startPrimary(final boolean parallelWrites) {
        primary = ReplicaTestAccount.open("PRIM", parallelWrites);
        primary.run("CREATE DATABASE src", "USE SCHEMA src.public",
            "CREATE TABLE t (id INT, name VARCHAR)", "INSERT INTO t VALUES (1, 'one')",
            "CREATE SEQUENCE seq START = 5", "SELECT seq.NEXTVAL");
    }

    private void restartSecondary(final boolean parallelWrites, final Properties settings) {
        secondary.close();
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, settings);
    }

    private int refreshFiles() {
        final File[] files = dir.resolve("wal-replicas").toFile().listFiles();
        return files == null ? 0 : files.length;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshedSecondaryDatabaseComesBackFromASavedSnapshot(final boolean parallelWrites) {
        startPrimary(parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, saved());
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
        restartSecondary(parallelWrites, saved());
        assertEquals("1|one", secondary.say("SELECT id, name FROM rep.public.t"));
        assertEquals("SEQ|REP|PUBLIC|6|1", secondary.say("SHOW SEQUENCES IN SCHEMA rep.public").substring(0, 18));
        // It is still a secondary database, and the next refresh replaces what the snapshot brought back.
        primary.run("INSERT INTO t VALUES (2, 'two')");
        secondary.refresh("REP", primary, "SRC");
        assertEquals("1|one ;; 2|two", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theLogBringsBackEachRefreshWhereItWasAppliedAmongTheStatementsAroundIt(final boolean parallelWrites) {
        startPrimary(parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        secondary.replicate("rep", primary, "src");
        secondary.run("CREATE DATABASE own", "CREATE TABLE own.public.seen (at VARCHAR, id INT, name VARCHAR)");
        secondary.refresh("REP", primary, "SRC");
        secondary.run("INSERT INTO own.public.seen SELECT 'first', id, name FROM rep.public.t");
        primary.run("UPDATE t SET name = 'uno'", "INSERT INTO t VALUES (2, 'two')", "CREATE TABLE added (x INT)");
        secondary.refresh("REP", primary, "SRC");
        secondary.run("INSERT INTO own.public.seen SELECT 'second', id, name FROM rep.public.t");
        assertEquals(2, refreshFiles());
        // The primary's account is gone by the time the secondary's engine starts again.
        primary.close();
        primary = null;
        restartSecondary(parallelWrites, logged());
        assertEquals("", String.valueOf(secondary.engine().getWalReplayFailures()).replace("[]", ""));
        assertEquals("1|uno ;; 2|two", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
        assertEquals("ADDED ;; T", secondary.say("SELECT table_name FROM rep.information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' ORDER BY 1"));
        assertEquals("first|1|one ;; second|1|uno ;; second|2|two",
            secondary.say("SELECT at, id, name FROM own.public.seen ORDER BY 1, 2"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCheckpointHoldsWhatTheRefreshesBeforeItAppliedAndTheirFilesGo(final boolean parallelWrites) {
        startPrimary(parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
        assertEquals(1, refreshFiles());
        secondary.engine().checkpoint();
        assertEquals(0, refreshFiles());
        primary.run("INSERT INTO t VALUES (2, 'two')");
        secondary.refresh("REP", primary, "SRC");
        assertEquals(1, refreshFiles());
        restartSecondary(parallelWrites, logged());
        assertEquals("", String.valueOf(secondary.engine().getWalReplayFailures()).replace("[]", ""));
        assertEquals("1|one ;; 2|two", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshCutOffBeforeTheLogHoldsItIsNotThereAfterARestart(final boolean parallelWrites) {
        startPrimary(parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
        primary.run("INSERT INTO t VALUES (2, 'two')");
        secondary.engine().listenToReplicaRefreshes(new QuietReplicaRefreshListener() {
            @Override
            public void built(final String database) {
                // The copy lies beside the log under a name no record gives it, and the engine stops here.
                throw new IllegalStateException("the engine stops");
            }
        });
        assertThrows(IllegalStateException.class, new Executable() {
            @Override
            public void execute() {
                secondary.refresh("REP", primary, "SRC");
            }
        });
        assertEquals(2, refreshFiles());
        restartSecondary(parallelWrites, logged());
        assertEquals("", String.valueOf(secondary.engine().getWalReplayFailures()).replace("[]", ""));
        assertEquals("1|one", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
        assertEquals(1, refreshFiles());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshTheLogHoldsIsAppliedAtTheRestartThoughItsEngineStoppedBeforeItPutTheContentInPlace(
            final boolean parallelWrites) throws IOException {
        startPrimary(parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
        primary.run("INSERT INTO t VALUES (2, 'two')");
        final DatabaseCopy copy = primary.engine().copyOfDatabase("SRC");
        secondary.close();
        secondary = null;
        // What an engine leaves that stopped between its log's record of a refresh and the content's change in memory.
        final ReplicaRefreshFiles files = new ReplicaRefreshFiles(dir.resolve("wal-replicas"));
        final String ref = files.publish(files.write(copy, new HashMap<String, String>(), null));
        final WriteAheadLog log = new WriteAheadLog(dir.resolve("wal.log"));
        log.appendReplicaRefresh("REP", ref);
        log.close();
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        assertEquals("", String.valueOf(secondary.engine().getWalReplayFailures()).replace("[]", ""));
        assertEquals("1|one ;; 2|two", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementOfATransactionOpenAcrossARefreshReplaysOnTheSideOfTheRefreshItRanOn(
            final boolean parallelWrites) {
        startPrimary(parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        secondary.replicate("rep", primary, "src");
        secondary.run("CREATE DATABASE own", "CREATE TABLE own.public.seen (at VARCHAR, id INT, name VARCHAR)");
        secondary.refresh("REP", primary, "SRC");
        final SessionContext open = secondary.newSession();
        secondary.say(open, "BEGIN");
        secondary.say(open, "INSERT INTO own.public.seen SELECT 'before', id, name FROM rep.public.t");
        primary.run("UPDATE t SET name = 'uno'", "INSERT INTO t VALUES (2, 'two')");
        secondary.refresh("REP", primary, "SRC");
        secondary.say(open, "INSERT INTO own.public.seen SELECT 'after', id, name FROM rep.public.t");
        // Another session commits between the transaction's statements and its commit, on each side of the refresh.
        secondary.run("INSERT INTO own.public.seen VALUES ('other', 0, 'x')");
        secondary.say(open, "COMMIT");
        final String seen = "after|1|uno ;; after|2|two ;; before|1|one ;; other|0|x";
        assertEquals(seen, secondary.say("SELECT at, id, name FROM own.public.seen ORDER BY 1, 2"));
        restartSecondary(parallelWrites, logged());
        assertEquals("", String.valueOf(secondary.engine().getWalReplayFailures()).replace("[]", ""));
        assertEquals(seen, secondary.say("SELECT at, id, name FROM own.public.seen ORDER BY 1, 2"));
        assertEquals("1|uno ;; 2|two", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
    }

    private long tableId(final String table) {
        return secondary.engine().getCatalog().databaseExact("REP").schemaExact("PUBLIC").getTable(table)
            .getTableId();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSecondaryTableKeepsItsIdentityOverARestartFromTheLogAndTheRefreshAfterIt(
            final boolean parallelWrites) {
        startPrimary(parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
        final long id = tableId("T");
        restartSecondary(parallelWrites, logged());
        assertEquals(id, tableId("T"));
        primary.run("INSERT INTO t VALUES (2, 'two')");
        secondary.refresh("REP", primary, "SRC");
        assertEquals(id, tableId("T"));
        // And from a checkpoint's snapshot, which holds the identities with the database.
        secondary.engine().checkpoint();
        restartSecondary(parallelWrites, logged());
        primary.run("INSERT INTO t VALUES (3, 'three')");
        secondary.refresh("REP", primary, "SRC");
        assertEquals(id, tableId("T"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSecondaryTableKeepsItsIdentityOverARestartFromASavedSnapshot(final boolean parallelWrites) {
        startPrimary(parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, saved());
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
        final long id = tableId("T");
        restartSecondary(parallelWrites, saved());
        assertEquals(id, tableId("T"));
        primary.run("INSERT INTO t VALUES (2, 'two')");
        secondary.refresh("REP", primary, "SRC");
        assertEquals(id, tableId("T"));
    }

    private void startWithALargeTable(final boolean parallelWrites) {
        startPrimary(parallelWrites);
        primary.run("CREATE TABLE large AS SELECT SEQ4() AS id, RANDSTR(40, RANDOM()) AS v"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 5000))");
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        secondary.replicate("rep", primary, "src");
        secondary.refresh("REP", primary, "SRC");
    }

    private List<File> namedFiles() {
        return new ArrayList<>(Arrays.asList(dir.resolve("wal-replicas").toFile().listFiles()));
    }

    private long smallestRefresh() {
        long smallest = Long.MAX_VALUE;
        for (final File file : namedFiles()) {
            smallest = Math.min(smallest, file.length());
        }
        return smallest;
    }

    private String large(final ReplicaTestAccount account, final String table) {
        return account.say("SELECT COUNT(*), HASH_AGG(id, v) FROM " + table);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshWritesTheTablesThatChangedAndARestartFindsTheOthersWhereTheyStood(
            final boolean parallelWrites) {
        startWithALargeTable(parallelWrites);
        final long whole = smallestRefresh();
        assertTrue(whole > 200_000, String.valueOf(whole));
        // Written over what a refresh before it brought, and over what a checkpoint holds; and under another name.
        primary.run("INSERT INTO t VALUES (2, 'two')");
        secondary.refresh("REP", primary, "SRC");
        assertTrue(smallestRefresh() < whole / 5, String.valueOf(smallestRefresh()));
        primary.run("ALTER TABLE large RENAME TO grown", "CREATE TABLE large AS SELECT 7 AS id, 'new' AS v");
        secondary.refresh("REP", primary, "SRC");
        final String grown = large(primary, "src.public.grown");
        restartSecondary(parallelWrites, logged());
        assertEquals("[]", String.valueOf(secondary.engine().getWalReplayFailures()));
        assertEquals(grown, large(secondary, "rep.public.grown"));
        assertEquals("7|new", secondary.say("SELECT * FROM rep.public.large"));
        secondary.engine().checkpoint();
        primary.run("INSERT INTO t VALUES (3, 'three')", "ALTER TABLE grown RENAME TO older");
        secondary.refresh("REP", primary, "SRC");
        assertTrue(smallestRefresh() < whole / 5, String.valueOf(smallestRefresh()));
        restartSecondary(parallelWrites, logged());
        assertEquals("[]", String.valueOf(secondary.engine().getWalReplayFailures()));
        assertEquals(grown, large(secondary, "rep.public.older"));
        assertEquals("3", secondary.say("SELECT COUNT(*) FROM rep.public.t"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshWhoseRowsAnotherSessionsRefreshReplacedWritesThemAll(final boolean parallelWrites) {
        startWithALargeTable(parallelWrites);
        final DatabaseCopy between = primary.engine().copyOfDatabase("SRC");
        primary.run("INSERT INTO t VALUES (2, 'two')");
        final boolean[] once = new boolean[1];
        secondary.engine().listenToReplicaRefreshes(new QuietReplicaRefreshListener() {
            @Override
            public void built(final String database) {
                if (once[0]) {
                    return;
                }
                once[0] = true;
                // The refresh of the statement has written its file, and has not put its content in place.
                final Thread other = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        secondary.engine().applyReplica("REP", between);
                    }
                });
                other.start();
                try {
                    other.join(30_000);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                assertFalse(other.isAlive());
            }
        });
        secondary.refresh("REP", primary, "SRC");
        assertTrue(once[0]);
        // The first refresh's, the other session's and this one's: the first and the last hold the large table.
        int whole = 0;
        for (final File file : namedFiles()) {
            whole += file.length() > 200_000 ? 1 : 0;
        }
        assertEquals(3, refreshFiles());
        assertEquals(2, whole);
        final String large = large(primary, "src.public.large");
        restartSecondary(parallelWrites, logged());
        assertEquals("[]", String.valueOf(secondary.engine().getWalReplayFailures()));
        assertEquals("1|one ;; 2|two", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
        assertEquals(large, large(secondary, "rep.public.large"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshOverOneThatIsLostIsRefusedAtTheRestartAndTheNextOneBringsEverything(
            final boolean parallelWrites) throws IOException {
        startWithALargeTable(parallelWrites);
        final String first = large(primary, "src.public.large");
        // As many rows as before, so that their number does not tell.
        primary.run("UPDATE large SET v = 'lost' WHERE id < 100");
        final Set<File> before = new HashSet<>(namedFiles());
        secondary.refresh("REP", primary, "SRC");
        final List<File> lost = namedFiles();
        lost.removeAll(before);
        assertEquals(1, lost.size());
        primary.run("INSERT INTO t VALUES (2, 'two')");
        secondary.refresh("REP", primary, "SRC");
        secondary.close();
        Files.delete(lost.get(0).toPath());
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, logged());
        // The rows of the large table as the lost refresh brought them are nowhere, and no others stand in for them.
        assertEquals(2, secondary.engine().getWalReplayFailures().size());
        assertEquals("1|one", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
        assertEquals(first, large(secondary, "rep.public.large"));
        // What the next refresh writes does not lean on what the log lacks, however often it is read again.
        primary.run("INSERT INTO t VALUES (3, 'three')");
        secondary.refresh("REP", primary, "SRC");
        for (int i = 0; i < 2; i++) {
            assertEquals("1|one ;; 2|two ;; 3|three", secondary.say("SELECT id, name FROM rep.public.t ORDER BY 1"));
            assertEquals(large(primary, "src.public.large"), large(secondary, "rep.public.large"));
            restartSecondary(parallelWrites, logged());
            assertEquals(2, secondary.engine().getWalReplayFailures().size());
        }
    }
}
