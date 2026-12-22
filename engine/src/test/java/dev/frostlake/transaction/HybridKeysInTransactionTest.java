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
import org.junit.jupiter.api.Test;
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
 * A hybrid table's keys are judged against the table as the transaction sees it - a key it freed is free, one it took
 * is taken - and once more at COMMIT, against what other sessions committed meanwhile, so no two committed rows ever
 * share a key, whichever way sessions share the engine.
 */
public class HybridKeysInTransactionTest {

    private static final String TAKEN = "Primary key already exists";
    private static final String CODE_TAKEN = "Duplicate key value violates unique constraint \"SYS_INDEX_H_UNIQUE_CODE\"";
    private static final String ROWS =
        "SELECT LISTAGG(id || '=' || COALESCE(code, '-'), ',') WITHIN GROUP (ORDER BY id, code) FROM h";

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

    /** The hybrid table h of the rows 1=a and 2=b. */
    private void prepare(final String mode) {
        start(mode);
        run(a, "CREATE DATABASE d", "USE SCHEMA d.PUBLIC",
            "CREATE HYBRID TABLE h (id INT PRIMARY KEY, code VARCHAR UNIQUE)",
            "INSERT INTO h VALUES (1, 'a'), (2, 'b')");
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

    private void requireCommitRefused(final String cause) {
        final RuntimeException refusal = refused(a, "COMMIT");
        assertEquals("Failed to commit transaction", refusal.getMessage());
        assertEquals(cause, refusal.getCause().getMessage());
    }

    /** Both sessions read the rows, and where the log holds them an engine recovering from it does. */
    private void requireRows(final String mode, final String expected) {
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
    public void aKeyAnOpenTransactionFreedIsNotFreeToAnotherSession(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "DELETE FROM h WHERE id = 1", "UPDATE h SET id = 7, code = 'q' WHERE id = 2");
        // The rows are committed still, and come back with a ROLLBACK.
        assertEquals(TAKEN, refused(b, "INSERT INTO h VALUES (1, 'n')").getMessage());
        assertEquals(TAKEN, refused(b, "INSERT INTO h VALUES (2, 'm')").getMessage());
        assertEquals(CODE_TAKEN, refused(b, "INSERT INTO h VALUES (8, 'b')").getMessage());
        run(b, "INSERT INTO h VALUES (9, 'k')");
        run(a, "ROLLBACK");
        requireRows(mode, "1=a,2=b,9=k");
    }

    /**
     * Where DML applies at once a table holds a row from the statement that wrote it, so the second session to take
     * a key meets the first one's row and is refused at its statement, the first being free to commit.
     */
    @Test
    public void whereDmlAppliesAtOnceAKeyAnOpenTransactionTookIsRefusedToTheNextSession() {
        prepare("at once");
        run(a, "BEGIN", "UPDATE h SET id = 5, code = 'z' WHERE id = 1");
        assertEquals(TAKEN, refused(b, "INSERT INTO h VALUES (5, 'B')").getMessage());
        assertEquals(CODE_TAKEN, refused(b, "INSERT INTO h VALUES (3, 'z')").getMessage());
        run(a, "COMMIT");
        requireRows("at once", "2=b,5=z");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel"})
    public void aKeyAnotherSessionCommittedFirstIsRefusedAtCommit(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "UPDATE h SET id = 5 WHERE id = 1");
        run(b, "INSERT INTO h VALUES (5, 'B')");
        requireCommitRefused(TAKEN);
        requireRows(mode, "1=a,2=b,5=B");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel"})
    public void aUniqueValueAnotherSessionCommittedFirstIsRefusedAtCommit(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "UPDATE h SET code = 'z' WHERE id = 1");
        run(b, "INSERT INTO h VALUES (3, 'z')");
        requireCommitRefused(CODE_TAKEN);
        run(a, "BEGIN", "INSERT INTO h VALUES (4, 'y')");
        run(b, "INSERT INTO h VALUES (5, 'y')");
        requireCommitRefused(CODE_TAKEN);
        requireRows(mode, "1=a,2=b,3=z,5=y");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aDeletedRowsKeysMayBeInsertedAgain(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "DELETE FROM h WHERE id = 1", "INSERT INTO h VALUES (1, 'a')");
        assertEquals(TAKEN, refused(a, "INSERT INTO h VALUES (1, 'q')").getMessage());
        assertEquals(CODE_TAKEN, refused(a, "INSERT INTO h VALUES (7, 'a')").getMessage());
        run(a, "DELETE FROM h WHERE id = 1", "INSERT INTO h VALUES (1, 'new')", "COMMIT");
        requireRows(mode, "1=new,2=b");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aKeyAnUpdateFreedMayBeInsertedAndOneItTookMayNot(final String mode) {
        prepare(mode);
        run(a, "BEGIN", "UPDATE h SET id = 5, code = 'e' WHERE id = 1");
        assertEquals(TAKEN, refused(a, "INSERT INTO h VALUES (5, 'q')").getMessage());
        assertEquals(CODE_TAKEN, refused(a, "INSERT INTO h VALUES (6, 'e')").getMessage());
        assertEquals(TAKEN, refused(a, "INSERT INTO h VALUES (2, 'q')").getMessage());
        run(a, "INSERT INTO h VALUES (1, 'a')", "COMMIT");
        requireRows(mode, "1=a,2=b,5=e");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void anInsertOverwriteMayHoldTheKeysItReplaces(final String mode) {
        prepare(mode);
        run(a, "INSERT OVERWRITE INTO h VALUES (1, 'b'), (3, 'a')");
        assertEquals("1=b,3=a", run(b, ROWS));
        assertEquals(TAKEN, refused(a, "INSERT OVERWRITE INTO h VALUES (4, 'x'), (4, 'y')").getMessage());
        assertEquals("1=b,3=a", run(b, ROWS));
        run(a, "BEGIN", "INSERT INTO h VALUES (9, 'i')", "INSERT OVERWRITE INTO h VALUES (9, 'j'), (1, 'i')", "COMMIT");
        requireRows(mode, "1=i,9=j");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void keysThatSwapAreHeldAfterwards(final String mode) {
        prepare(mode);
        run(a, "UPDATE h SET id = 3 - id");
        assertEquals("1=b,2=a", run(b, ROWS));
        assertEquals(TAKEN, refused(b, "INSERT INTO h VALUES (1, 'x')").getMessage());
        assertEquals(TAKEN, refused(b, "INSERT INTO h VALUES (2, 'x')").getMessage());
        run(a, "UPDATE h SET id = id + 1");
        assertEquals(TAKEN, refused(b, "INSERT INTO h VALUES (2, 'x')").getMessage());
        assertEquals(TAKEN, refused(b, "INSERT INTO h VALUES (3, 'x')").getMessage());
        run(b, "INSERT INTO h VALUES (1, 'c')");
        requireRows(mode, "1=c,2=b,3=a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"turns", "parallel", "at once"})
    public void aMergeInsertsTheKeysItFrees(final String mode) {
        prepare(mode);
        run(a, "CREATE TABLE src (k INT, id INT, code VARCHAR)",
            "INSERT INTO src VALUES (1, 1, 'a'), (8, 1, 'fresh'), (2, 2, 'b')");
        run(a, """
            MERGE INTO h USING src ON h.id = src.k
              WHEN MATCHED AND src.k = 1 THEN DELETE
              WHEN MATCHED THEN UPDATE SET id = 12
              WHEN NOT MATCHED THEN INSERT (id, code) VALUES (src.id, src.code)""");
        assertEquals("1=fresh,12=b", run(b, ROWS));
        run(a, "DELETE FROM src", "INSERT INTO src VALUES (1, 20, 'x'), (50, 20, 'y')");
        assertEquals(TAKEN, refused(a, """
            MERGE INTO h USING src ON h.id = src.k
              WHEN MATCHED THEN UPDATE SET id = src.id
              WHEN NOT MATCHED THEN INSERT (id, code) VALUES (src.id, src.code)""").getMessage());
        requireRows(mode, "1=fresh,12=b");
    }
}
