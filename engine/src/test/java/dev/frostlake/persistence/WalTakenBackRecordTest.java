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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;
import dev.frostlake.transaction.Transaction;
import dev.frostlake.transaction.TransactionOutcome;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A COMMIT the log has taken and whose writes then do not apply is taken out of the log before its session is told that
 * it failed: a restart at any later moment does not bring it back, without waiting for a checkpoint. Where the disk
 * refuses even that, the session is told that the outcome is not certain, and the log takes nothing more until it is put
 * right.
 */
public class WalTakenBackRecordTest {

    private static final String REFUSED = "Failed to commit transaction";
    private static final String UNCERTAIN = "; the write-ahead log could not be corrected either, so whether the work is"
        + " there after a restart is not certain, and nothing more is logged until it can be corrected";

    @TempDir
    Path dir;

    private final List<ConcurrentDatabaseEngine> engines = new ArrayList<ConcurrentDatabaseEngine>();
    private ConcurrentDatabaseEngine engine;
    private SessionContext a;
    private SessionContext b;
    private SessionContext c;
    private int restarts;

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine started : engines) {
            started.shutdown();
        }
    }

    private ConcurrentDatabaseEngine start(final Path data, final boolean parallel) throws IOException {
        // The stages' directory first: an engine takes files beside no log for a former run's.
        Files.createDirectories(data.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallel));
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, data.resolve("wal.log").toString());
        final ConcurrentDatabaseEngine started = new ConcurrentDatabaseEngine(config);
        engines.add(started);
        return started;
    }

    /** Three sessions over t, which holds 1, and u, which is empty. */
    private void prepare(final boolean parallel) throws IOException {
        engine = start(dir.resolve("data"), parallel);
        a = engine.createSession();
        b = engine.createSession();
        c = engine.createSession();
        run(a, "CREATE DATABASE d", "USE SCHEMA d.PUBLIC", "CREATE TABLE t (x INT)", "CREATE TABLE u (x INT)",
            "INSERT INTO t VALUES (1)");
        run(b, "USE SCHEMA d.PUBLIC");
        run(c, "USE SCHEMA d.PUBLIC");
    }

    private void run(final SessionContext session, final String... statements) {
        for (final String statement : statements) {
            engine.executeQuery(statement, session);
        }
    }

    private RuntimeException refused(final SessionContext session, final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql, session);
            }
        });
    }

    private static String values(final ConcurrentDatabaseEngine on, final String table) {
        final StringBuilder all = new StringBuilder();
        for (final Row row : on.executeQuery("SELECT x FROM d.PUBLIC." + table + " ORDER BY x", on.createSession())
                .getRows()) {
            all.append(all.length() > 0 ? "," : "").append(row.getValue(0));
        }
        return all.toString();
    }

    /** What an engine started now on the files as they are answers: the first one's process ended at this moment. */
    private String afterACrash(final boolean parallel) throws IOException {
        restarts++;
        final ConcurrentDatabaseEngine restarted =
            start(DirectoryCopies.copy(dir.resolve("data"), dir.resolve("crash" + restarts)), parallel);
        assertEquals("[]", restarted.getEngine().getWalReplayFailures().toString());
        final String held = "t " + values(restarted, "t") + " u " + values(restarted, "u");
        restarted.shutdown();
        return held;
    }

    /** The transaction a session just wrote in fails once its rows are written. */
    private void failAtTheEnd(final Transaction open) {
        open.onOutcome(new TransactionOutcome() {
            @Override
            public void committed() {
                throw new IllegalStateException("the end failed");
            }

            @Override
            public void rolledBack() {
                // Nothing to take back.
            }
        });
    }

    /** Begins a transaction in a session, runs statements in it and answers it. */
    private Transaction begin(final SessionContext session, final String... statements) {
        final List<Transaction> before =
            new ArrayList<Transaction>(engine.getEngine().getTransactionManager().getActiveTransactions());
        run(session, "BEGIN");
        run(session, statements);
        Transaction begun = null;
        for (final Transaction open : engine.getEngine().getTransactionManager().getActiveTransactions()) {
            if (!before.contains(open)) {
                begun = open;
            }
        }
        assertNotNull(begun);
        return begun;
    }

    /** Puts a log that can be told to refuse in the engine's place of its own. */
    private RefusingLog refusingLog() throws Exception {
        final Field field = DatabaseEngine.class.getDeclaredField("wal");
        field.setAccessible(true);
        ((WriteAheadLog) field.get(engine.getEngine())).close();
        final RefusingLog log = new RefusingLog(dir.resolve("data").resolve("wal.log"));
        log.readAll();
        field.set(engine.getEngine(), log);
        return log;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRestartDoesNotBringBackWhatFailed(final boolean parallel) throws IOException {
        prepare(parallel);
        // Held open all along, so no checkpoint can be written.
        begin(c, "INSERT INTO u VALUES (100)");
        failAtTheEnd(begin(a, "INSERT INTO t VALUES (2)", "UPDATE t SET x = 10 WHERE x = 1"));
        final RuntimeException failure = refused(a, "COMMIT");
        assertEquals(REFUSED, failure.getMessage());
        assertEquals("the end failed", failure.getCause().getMessage());
        assertEquals("1", values(engine, "t"));
        assertEquals("t 1 u ", afterACrash(parallel));
        run(b, "INSERT INTO t VALUES (3)");
        assertEquals("t 1,3 u ", afterACrash(parallel));
        run(c, "COMMIT");
        assertEquals("t 1,3 u 100", afterACrash(parallel));
    }

    /** A statement of a transaction that was open across the failed commit replays on its own side of it. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theRecordsAroundItKeepTheirPlaces(final boolean parallel) throws IOException {
        prepare(parallel);
        begin(c, "INSERT INTO u SELECT COUNT(*) FROM t");
        failAtTheEnd(begin(a, "INSERT INTO t VALUES (2)"));
        assertEquals(REFUSED, refused(a, "COMMIT").getMessage());
        run(b, "INSERT INTO t VALUES (3)");
        run(c, "INSERT INTO u SELECT 10 * COUNT(*) FROM t");
        run(b, "INSERT INTO t VALUES (4)");
        run(c, "COMMIT");
        assertEquals("1,20", values(engine, "u"));
        assertEquals("t 1,3,4 u 1,20", afterACrash(parallel));
        engine.getEngine().checkpoint();
        assertEquals("t 1,3,4 u 1,20", afterACrash(parallel));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRecordThatCannotBeTakenBackIsSaidToBeUncertain(final boolean parallel) throws Exception {
        prepare(parallel);
        final RefusingLog log = refusingLog();
        begin(c, "INSERT INTO u VALUES (100)");
        failAtTheEnd(begin(a, "INSERT INTO t VALUES (2)"));
        log.refuseCorrections(true);
        final RuntimeException uncertain = refused(a, "COMMIT");
        assertEquals(REFUSED + ": Read-only file system" + UNCERTAIN, uncertain.getMessage());
        assertEquals("the end failed", uncertain.getCause().getMessage());
        assertEquals("1", values(engine, "t"));
        // Nothing follows the record while it stands: neither a commit nor the other session's.
        assertEquals("WAL append failed: Read-only file system", refused(b, "INSERT INTO t VALUES (3)").getMessage());
        assertEquals("1", values(engine, "t"));
        log.refuseCorrections(false);
        run(b, "INSERT INTO t VALUES (4)");
        assertEquals("t 1,4 u ", afterACrash(parallel));
        run(c, "COMMIT");
        assertEquals("t 1,4 u 100", afterACrash(parallel));
    }

    /** With no transaction open the statement's end writes the checkpoint, whose marker leaves the record behind. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCheckpointLeavesItBehind(final boolean parallel) throws Exception {
        prepare(parallel);
        final RefusingLog log = refusingLog();
        failAtTheEnd(begin(a, "INSERT INTO t VALUES (2)"));
        log.refuseCorrections(true);
        assertEquals(REFUSED + ": Read-only file system" + UNCERTAIN, refused(a, "COMMIT").getMessage());
        assertEquals("t 1 u ", afterACrash(parallel));
        run(b, "INSERT INTO t VALUES (3)");
        assertEquals("t 1,3 u ", afterACrash(parallel));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anAppendTheDiskRefusesIsCutOff(final boolean parallel) throws Exception {
        prepare(parallel);
        final RefusingLog log = refusingLog();
        begin(c, "INSERT INTO u VALUES (100)");
        log.refuseForce(true);
        assertEquals("WAL append failed: The disk is full", refused(b, "INSERT INTO t VALUES (3)").getMessage());
        assertEquals("1", values(engine, "t"));
        assertEquals("t 1 u ", afterACrash(parallel));
        // The record is whole in the file, and cannot be cut off: a restart may read it.
        log.refuseCorrections(true);
        assertEquals("WAL append failed: The disk is full" + UNCERTAIN,
            refused(b, "INSERT INTO t VALUES (4)").getMessage());
        assertEquals("1", values(engine, "t"));
        log.refuseForce(false);
        assertEquals("WAL append failed: Read-only file system", refused(b, "INSERT INTO t VALUES (5)").getMessage());
        log.refuseCorrections(false);
        run(b, "INSERT INTO t VALUES (6)");
        assertEquals("t 1,6 u ", afterACrash(parallel));
    }

    /** A checkpoint whose marker cannot be cut off again keeps its snapshot, which a restart may start from. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aMarkerThatStandsKeepsItsSnapshot(final boolean parallel) throws Exception {
        prepare(parallel);
        final RefusingLog log = refusingLog();
        log.refuseForce(true);
        log.refuseCorrections(true);
        engine.getEngine().checkpoint();
        assertEquals("t 1 u ", afterACrash(parallel));
        log.refuseForce(false);
        log.refuseCorrections(false);
        run(b, "INSERT INTO t VALUES (3)");
        assertEquals("t 1,3 u ", afterACrash(parallel));
    }
}
