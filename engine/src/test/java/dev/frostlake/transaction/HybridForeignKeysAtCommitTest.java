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

package dev.frostlake.transaction;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A hybrid table's foreign keys are judged once more at COMMIT, against what other sessions committed since the
 * statements ran: no committed child row names a parent row that is gone, whichever of the two sessions commits last
 * and whichever way sessions share the engine: taking turns or writing in parallel, their DML buffered until the
 * COMMIT and kept by the write-ahead log, or applied at once, where a COMMIT that is refused takes back what its
 * statements wrote.
 */
public class HybridForeignKeysAtCommitTest {

    private static final String KEY = "Foreign key constraint \"SYS_INDEX_C_FOREIGN_KEY_PID_P_ID\" was violated.";
    private static final String FAR_KEY = "Foreign key constraint \"SYS_INDEX_FAR_FOREIGN_KEY_PID_P_ID\" was violated.";
    private static final String ROWS = """
        SELECT LISTAGG(r, ' ') WITHIN GROUP (ORDER BY k, id)
          FROM (SELECT 1 AS k, id, 'p' || id || v AS r FROM d.PUBLIC.p
                UNION ALL SELECT 2, id, 'c' || id || '>' || pid FROM d.PUBLIC.c)""";

    @TempDir
    Path dir;

    private final List<ConcurrentDatabaseEngine> engines = new ArrayList<ConcurrentDatabaseEngine>();
    private ConcurrentDatabaseEngine engine;
    private SessionContext a;
    private SessionContext b;

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine started : engines) {
            started.shutdown();
        }
    }

    private void start(final String mode) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf("parallel".equals(mode)));
        config.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, String.valueOf(!"at once".equals(mode)));
        // The write-ahead log takes buffered DML: where DML applies at once the engine runs without it.
        if (!"at once".equals(mode)) {
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        }
        engine = new ConcurrentDatabaseEngine(config);
        engines.add(engine);
        a = engine.createSession();
        b = engine.createSession();
    }

    /** The parent p of the rows 1, 2 and 3, and its child c of one row, 11, which names 1. */
    private void prepare(final String mode) {
        start(mode);
        run(a, "CREATE DATABASE d", "USE SCHEMA d.PUBLIC",
            "CREATE HYBRID TABLE p (id INT PRIMARY KEY, v VARCHAR)",
            "CREATE HYBRID TABLE c (id INT PRIMARY KEY, pid INT, FOREIGN KEY (pid) REFERENCES p (id))",
            "INSERT INTO p VALUES (1, 'a'), (2, 'b'), (3, 'c')", "INSERT INTO c VALUES (11, 1)");
        run(b, "USE SCHEMA d.PUBLIC");
    }

    private String run(final SessionContext session, final String... statements) {
        String last = null;
        for (final String statement : statements) {
            final List<Row> rows = engine.executeQuery(statement, session).getRows();
            last = rows.isEmpty() ? null : String.valueOf(rows.get(0).getValue(0));
        }
        return last;
    }

    private RuntimeException refused(final SessionContext session, final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql, session);
            }
        });
    }

    private void requireCommitRefused(final SessionContext session, final String cause) {
        final RuntimeException refusal = refused(session, "COMMIT");
        assertEquals("Failed to commit transaction", refusal.getMessage());
        assertEquals(cause, refusal.getCause().getMessage());
    }

    /** Both sessions read the rows, and where the log holds them an engine recovering from it does. */
    private void requireRows(final String mode, final String expected) {
        run(a, "USE SCHEMA d.PUBLIC");
        assertEquals(expected, run(a, ROWS));
        assertEquals(expected, run(b, ROWS));
        if ("at once".equals(mode)) {
            return;
        }
        // The process ends here.
        start(mode);
        assertTrue(engine.getEngine().getWalReplayFailures().isEmpty(),
            String.valueOf(engine.getEngine().getWalReplayFailures()));
        run(a, "USE SCHEMA d.PUBLIC");
        assertEquals(expected, run(a, ROWS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aParentAnotherSessionDeletedIsMissedAtCommit(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "INSERT INTO c VALUES (12, 2)");
        run(b, "DELETE FROM p WHERE id = 2");
        requireCommitRefused(a, KEY);
        requireRows(mode, "p1a p3c c11>1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aParentAnOpenTransactionWroteIsNoParentToAnotherSession(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "INSERT INTO p VALUES (4, 'd')", "UPDATE p SET id = 5 WHERE id = 3");
        assertEquals(KEY, refused(b, "INSERT INTO c VALUES (12, 4)").getMessage());
        assertEquals(KEY, refused(b, "INSERT INTO c VALUES (12, 5)").getMessage());
        // The row the transaction renumbered is still the committed one.
        run(b, "INSERT INTO c VALUES (13, 3)");
        run(a, "ROLLBACK");
        requireRows(mode, "p1a p2b p3c c11>1 c13>3");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aChildAnOpenTransactionWroteHoldsNoParentBack(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "INSERT INTO c VALUES (12, 2)", "DELETE FROM c WHERE id = 11");
        // The child row that names 2 is not committed, and the one that names 1 still is.
        run(b, "DELETE FROM p WHERE id = 2");
        assertEquals(KEY, refused(b, "DELETE FROM p WHERE id = 1").getMessage());
        requireCommitRefused(a, KEY);
        requireRows(mode, "p1a p3c c11>1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aParentWhoseKeyAnotherSessionChangedIsMissedAtCommit(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "UPDATE c SET pid = 2 WHERE id = 11");
        run(b, "UPDATE p SET id = 20 WHERE id = 2");
        requireCommitRefused(a, KEY);
        requireRows(mode, "p1a p3c p20b c11>1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aChildAnotherSessionInsertedHoldsItsParentAtCommit(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "DELETE FROM p WHERE id = 2");
        run(b, "INSERT INTO c VALUES (12, 2)");
        requireCommitRefused(a, KEY);
        run(a, "BEGIN", "UPDATE p SET id = 30 WHERE id = 3");
        run(b, "UPDATE c SET pid = 3 WHERE id = 12");
        requireCommitRefused(a, KEY);
        requireRows(mode, "p1a p2b p3c c11>1 c12>3");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void twoOpenTransactionsAreJudgedInTheOrderTheyCommit(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "INSERT INTO c VALUES (12, 2)");
        run(b, "BEGIN", "DELETE FROM p WHERE id = 2");
        run(a, "COMMIT");
        requireCommitRefused(b, KEY);
        run(a, "BEGIN", "INSERT INTO c VALUES (13, 3)");
        run(b, "BEGIN", "DELETE FROM p WHERE id = 3", "COMMIT");
        requireCommitRefused(a, KEY);
        requireRows(mode, "p1a p2b c11>1 c12>2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aTransactionsOwnParentAndChildAreJudgedTogether(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "INSERT INTO p VALUES (4, 'd')", "INSERT INTO c VALUES (14, 4)", "COMMIT");
        // The child leaves first, then its parent.
        run(a, "BEGIN", "DELETE FROM c WHERE id = 14", "DELETE FROM p WHERE id = 4", "COMMIT");
        assertEquals(KEY, refused(a, "INSERT INTO c VALUES (14, 4)").getMessage());
        // A parent's new key, and the key another row takes over.
        run(a, "BEGIN", "UPDATE p SET id = 5 WHERE id = 2", "INSERT INTO p VALUES (2, 'x')",
            "INSERT INTO c VALUES (15, 5), (12, 2)", "COMMIT");
        run(a, "BEGIN", "UPDATE c SET pid = 3 WHERE id = 11", "UPDATE p SET id = 6 WHERE id = 1",
            "UPDATE c SET pid = 6 WHERE id = 11", "COMMIT");
        requireRows(mode, "p2x p3c p5b p6a c11>6 c12>2 c15>5");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aChildInsertedMeanwhileIsNotLeftBehindWhenBothAreRemoved(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "DELETE FROM c WHERE pid = 1", "DELETE FROM p WHERE id = 1");
        run(b, "INSERT INTO c VALUES (16, 1)");
        requireCommitRefused(a, KEY);
        run(a, "BEGIN", "DELETE FROM c WHERE pid = 1", "DELETE FROM p WHERE id = 1", "COMMIT");
        requireRows(mode, "p2b p3c");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aParentThatLeftAndCameBackIsHeld(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "INSERT INTO c VALUES (12, 2)");
        run(b, "DELETE FROM p WHERE id = 2", "INSERT INTO p VALUES (2, 'again')");
        run(a, "COMMIT");
        run(a, "BEGIN", "DELETE FROM p WHERE id = 3", "INSERT INTO p VALUES (3, 'new')");
        run(b, "INSERT INTO c VALUES (13, 3)");
        run(a, "COMMIT");
        requireRows(mode, "p1a p2again p3new c11>1 c12>2 c13>3");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aParentInAnotherSchemaIsJudged(final String mode) {
        prepare(mode);
        run(a, "CREATE SCHEMA s", "CREATE HYBRID TABLE s.far (id INT PRIMARY KEY, pid INT REFERENCES d.PUBLIC.p (id))",
            "USE SCHEMA d.s", "BEGIN", "INSERT INTO far VALUES (1, 3)");
        run(b, "DELETE FROM p WHERE id = 3");
        requireCommitRefused(a, FAR_KEY);
        run(b, "BEGIN", "DELETE FROM p WHERE id = 2");
        run(a, "INSERT INTO far VALUES (2, 2)");
        requireCommitRefused(b, FAR_KEY);
        assertEquals("2>2", run(a, "SELECT LISTAGG(id || '>' || pid, ' ') FROM far"));
        requireRows(mode, "p1a p2b c11>1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aKeyOnAUniqueColumnAndOneOfTwoColumnsAreJudged(final String mode) {
        prepare(mode);
        run(a, "CREATE HYBRID TABLE pp (x INT, y INT, z VARCHAR UNIQUE, PRIMARY KEY (x, y))",
            "CREATE HYBRID TABLE cc (id INT PRIMARY KEY, x INT, y INT, z VARCHAR,"
                + " FOREIGN KEY (x, y) REFERENCES pp (x, y), FOREIGN KEY (z) REFERENCES pp (z))",
            "INSERT INTO pp VALUES (1, 1, 'k'), (1, 2, 'l'), (2, 1, 'm')",
            "BEGIN", "INSERT INTO cc VALUES (1, 1, 2, 'k')");
        run(b, "DELETE FROM pp WHERE y = 2");
        requireCommitRefused(a,
            "Foreign key constraint \"SYS_INDEX_CC_FOREIGN_KEY_X_Y_PP_X_Y\" was violated.");
        run(a, "BEGIN", "INSERT INTO cc VALUES (1, 1, 1, 'm')");
        run(b, "UPDATE pp SET z = 'n' WHERE z = 'm'");
        requireCommitRefused(a, "Foreign key constraint \"SYS_INDEX_CC_FOREIGN_KEY_Z_PP_Z\" was violated.");
        run(a, "BEGIN", "INSERT INTO cc VALUES (1, 1, 1, 'n')", "COMMIT");
        assertEquals("1", run(b, "SELECT COUNT(*) FROM cc"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aTableThatReferencesItselfIsJudged(final String mode) {
        prepare(mode);
        run(a, "CREATE HYBRID TABLE staff (id INT PRIMARY KEY, boss INT REFERENCES staff (id))",
            "INSERT INTO staff VALUES (1, 1), (2, 2)",
            "BEGIN", "INSERT INTO staff VALUES (3, 2), (4, 4), (5, 3)");
        run(b, "INSERT INTO staff VALUES (6, 2)");
        run(a, "COMMIT", "BEGIN", "DELETE FROM staff WHERE id = 4");
        run(b, "INSERT INTO staff VALUES (7, 4)");
        requireCommitRefused(a, "Foreign key constraint \"SYS_INDEX_STAFF_FOREIGN_KEY_BOSS_STAFF_ID\" was violated.");
        assertEquals("1>1 2>2 3>2 4>4 5>3 6>2 7>4",
            run(b, "SELECT LISTAGG(id || '>' || boss, ' ') WITHIN GROUP (ORDER BY id) FROM staff"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void rowsOfOneTableThatNameEachOtherLeaveTogether(final String mode) {
        prepare(mode);
        run(a, "CREATE HYBRID TABLE staff (id INT PRIMARY KEY, boss INT REFERENCES staff (id))",
            "INSERT INTO staff VALUES (1, 1), (2, 2)", "INSERT INTO staff VALUES (3, 2), (4, 3)");
        final String key = "Foreign key constraint \"SYS_INDEX_STAFF_FOREIGN_KEY_BOSS_STAFF_ID\" was violated.";
        assertEquals(key, refused(a, "DELETE FROM staff WHERE id = 3").getMessage());
        run(a, "DELETE FROM staff WHERE id > 1");
        run(a, "UPDATE staff SET id = 8, boss = 8", "INSERT INTO staff VALUES (9, 8)");
        assertEquals(key, refused(a, "UPDATE staff SET id = 7, boss = 7 WHERE id = 8").getMessage());
        assertEquals("8>8 9>8",
            run(b, "SELECT LISTAGG(id || '>' || boss, ' ') WITHIN GROUP (ORDER BY id) FROM staff"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aDroppedParentTakesTheKeyAlong(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "INSERT INTO c VALUES (12, 2)");
        run(b, "DROP TABLE p");
        run(a, "COMMIT");
        assertEquals("11>1 12>2", run(b, "SELECT LISTAGG(id || '>' || pid, ' ') WITHIN GROUP (ORDER BY id) FROM c"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aRefusedCommitLeavesNothingOfItsOtherTables(final String mode) {
        prepare(mode);
        run(a, "CREATE TABLE plain (k INT)", "BEGIN", "INSERT INTO plain VALUES (1)", "INSERT INTO c VALUES (12, 2)");
        run(b, "DELETE FROM p WHERE id = 2");
        requireCommitRefused(a, KEY);
        assertEquals("0", run(b, "SELECT COUNT(*) FROM plain"));
        assertEquals("null", run(a, "SELECT CURRENT_TRANSACTION()"), "the transaction has ended");
        run(a, "INSERT INTO c VALUES (12, 3)");
        requireRows(mode, "p1a p3c c11>1 c12>3");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void anInsertOverwriteKeepsTheKeysChildrenName(final String mode) {
        prepare(mode);
        assertEquals(KEY, refused(a, "INSERT OVERWRITE INTO p VALUES (2, 'b')").getMessage());
        assertEquals(KEY, refused(a, "INSERT OVERWRITE ALL INTO p VALUES (n, 'z') SELECT 7 AS n").getMessage());
        run(a, "INSERT OVERWRITE INTO p VALUES (1, 'A'), (4, 'd')", "BEGIN", "INSERT OVERWRITE INTO p VALUES (1, 'B')");
        run(b, "INSERT INTO c VALUES (14, 4)");
        requireCommitRefused(a, KEY);
        requireRows(mode, "p1A p4d c11>1 c14>4");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aMergeIsJudgedAtCommit(final String mode) {
        prepare(mode);
        run(a, "BEGIN", """
            MERGE INTO c USING (SELECT 11 AS id, 2 AS pid UNION ALL SELECT 13, 3) s ON c.id = s.id
              WHEN MATCHED THEN UPDATE SET pid = s.pid
              WHEN NOT MATCHED THEN INSERT VALUES (s.id, s.pid)""");
        run(b, "DELETE FROM p WHERE id = 3");
        requireCommitRefused(a, KEY);
        requireRows(mode, "p1a p2b c11>1");
    }
}
