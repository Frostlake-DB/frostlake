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
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement that fails, a transaction that rolls back and a COMMIT that is refused leave no change behind for
 * anything that reads a table's changes: a stream on the table, an append-only one, a stream on a view of it, the
 * versions a stream's backlog lists, a CHANGES clause from a stream or from a statement, and a dynamic table's
 * refresh with the stream on it. What the statements that stood changed is listed, and nothing else, whichever way
 * the engine applies DML: buffered until the COMMIT, with sessions taking turns or writing in parallel - both on the
 * write-ahead log, which an engine recovering from it reads the same changes from - or applied at once.
 */
public class UndoneStatementLeavesNoChangeRecordTest {

    private static final String IN_X = "DML operation to table W failed on column X with error: ";
    private static final String NULL_X = IN_X + "NULL result in a non-nullable column";
    private static final String C_KEY = "Foreign key constraint \"SYS_INDEX_C_FOREIGN_KEY_PID_P_ID\" was violated.";
    private static final String STREAM = "SELECT x, METADATA$ACTION, METADATA$ISUPDATE FROM s ORDER BY x, 2";
    private static final String APPENDS = "SELECT x, METADATA$ACTION FROM sa ORDER BY x";
    private static final String VIEW_STREAM = "SELECT x, METADATA$ACTION FROM vs ORDER BY x, 2";
    private static final String BACKLOG =
        "SELECT DML_MODE, ROWS_ADDED, ROWS_REMOVED FROM TABLE(SYSTEM$STREAM_BACKLOG('s'))";
    private static final String SINCE_STREAM =
        "SELECT x, METADATA$ACTION FROM w CHANGES (INFORMATION => DEFAULT) AT (STREAM => 's') ORDER BY x, 2";
    private static final String SINCE_STATEMENT =
        "SELECT x, METADATA$ACTION FROM w CHANGES (INFORMATION => DEFAULT) AT (STATEMENT => $q0) ORDER BY x, 2";
    private static final String APPENDS_SINCE_STATEMENT =
        "SELECT x, METADATA$ACTION FROM w CHANGES (INFORMATION => APPEND_ONLY) AT (STATEMENT => $q0) ORDER BY x";

    @TempDir
    Path dir;

    private final List<ConcurrentDatabaseEngine> engines = new ArrayList<ConcurrentDatabaseEngine>();
    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private SessionContext other;

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine started : engines) {
            started.shutdown();
        }
    }

    /** Starts an engine: on the write-ahead log where DML is buffered until the COMMIT, without it otherwise. */
    private void start(final boolean parallelWrites, final boolean deferredApply) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        config.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, String.valueOf(deferredApply));
        if (deferredApply) {
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        }
        engine = new ConcurrentDatabaseEngine(config);
        engines.add(engine);
        session = engine.createSession();
        other = engine.createSession();
    }

    /**
     * The table w of the rows 1, 2 and 3 with a stream, an append-only stream and a view stream on it, a dynamic
     * table of its rows with a stream of its own, and src, whose second row holds a NULL that w does not take.
     */
    private void prepare(final boolean parallelWrites, final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("CREATE DATABASE d", "USE SCHEMA d.PUBLIC", "CREATE WAREHOUSE wh", "CREATE TABLE w (x INT NOT NULL)",
            "INSERT INTO w VALUES (1), (2), (3)", "SET q0 = LAST_QUERY_ID()", "CREATE TABLE src (k INT, a INT)",
            "INSERT INTO src VALUES (1, 2), (2, NULL)", "CREATE STREAM s ON TABLE w",
            "CREATE STREAM sa ON TABLE w APPEND_ONLY = TRUE", "CREATE VIEW v AS SELECT x FROM w WHERE x > 0",
            "CREATE STREAM vs ON VIEW v",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = wh AS SELECT x FROM w",
            "CREATE STREAM dts ON DYNAMIC TABLE dt");
        engine.executeQuery("USE SCHEMA d.PUBLIC", other);
    }

    private String run(final String... statements) {
        String last = null;
        for (final String statement : statements) {
            last = rows(statement, session);
        }
        return last;
    }

    private String rows(final String statement, final SessionContext reader) {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery(statement, reader).getRows()) {
            text.append(text.length() > 0 ? " | " : "");
            for (int i = 0; i < row.getValues().size(); i++) {
                text.append(i > 0 ? "," : "").append(row.getValue(i));
            }
        }
        return text.toString();
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql, session);
            }
        }, sql).getMessage();
    }

    /** Every reader of w's changes lists these, the inserts among them alone where only inserts are asked for. */
    private void requireChanges(final String changes, final String withFlags, final String appends) {
        assertEquals(withFlags, run(STREAM));
        assertEquals(withFlags, rows(STREAM, other));
        assertEquals(appends, run(APPENDS));
        assertEquals(changes, run(VIEW_STREAM));
        assertEquals(changes, run(SINCE_STREAM));
        assertEquals(changes, run(SINCE_STATEMENT));
        assertEquals(appends, run(APPENDS_SINCE_STATEMENT));
        assertEquals(String.valueOf(!changes.isEmpty()), run("SELECT SYSTEM$STREAM_HAS_DATA('s')"));
    }

    /** The dynamic table, refreshed, holds these rows, and the stream on it lists these changes. */
    private void requireRefreshed(final String held, final String changes) {
        run("ALTER DYNAMIC TABLE dt REFRESH");
        assertEquals(held, run("SELECT x FROM dt ORDER BY x"));
        assertEquals(changes, run("SELECT x, METADATA$ACTION FROM dts ORDER BY x, 2"));
    }

    /** Where the log holds the statements, an engine recovering from it lists the same changes. */
    private void requireRecovered(final boolean parallelWrites, final boolean deferredApply, final String withFlags,
                                  final String appends) {
        if (deferredApply) {
            // The process ends here.
            start(parallelWrites, true);
            assertTrue(engine.getEngine().getWalReplayFailures().isEmpty(),
                String.valueOf(engine.getEngine().getWalReplayFailures()));
            run("USE SCHEMA d.PUBLIC");
            assertEquals(withFlags, run(STREAM));
            assertEquals(appends, run(APPENDS));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aStatementRefusedOutsideATransactionLeavesNoChange(final boolean parallelWrites,
                                                                  final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        // Each has written rows by the time it meets the row it cannot write.
        assertEquals(NULL_X, refusal("INSERT INTO w SELECT a + 10 FROM src ORDER BY k"));
        assertEquals(IN_X + "Division by zero", refusal("UPDATE w SET x = 12 / (x - 3)"));
        assertEquals("Division by zero", refusal("DELETE FROM w WHERE 6 / (x - 3) > 0"));
        assertEquals(NULL_X, refusal("MERGE INTO w USING (SELECT a FROM src ORDER BY k) q ON w.x = q.a"
            + " WHEN MATCHED THEN DELETE WHEN NOT MATCHED THEN INSERT (x) VALUES (q.a)"));
        assertEquals(NULL_X, refusal("INSERT OVERWRITE INTO w SELECT a FROM src ORDER BY k"));
        requireChanges("", "", "");
        assertEquals("", run(BACKLOG));
        requireRefreshed("1 | 2 | 3", "");
        // The next statement's version counts its own rows alone.
        run("INSERT INTO w VALUES (9)");
        requireChanges("9,INSERT", "9,INSERT,false", "9,INSERT");
        assertEquals("INSERT,4,3", run(BACKLOG));
        requireRefreshed("1 | 2 | 3 | 9", "9,INSERT");
        requireRecovered(parallelWrites, deferredApply, "9,INSERT,false", "9,INSERT");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aTransactionListsTheStatementsThatStood(final boolean parallelWrites, final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        run("BEGIN", "INSERT INTO w VALUES (4)");
        assertEquals(NULL_X, refusal("INSERT INTO w SELECT a + 10 FROM src ORDER BY k"));
        assertEquals(IN_X + "Division by zero", refusal("UPDATE w SET x = 12 / (x - 3)"));
        assertEquals(NULL_X, refusal("INSERT OVERWRITE INTO w SELECT a FROM src ORDER BY k"));
        // A block's completed statements stand, and so does what a handler wrote after the statement it caught.
        assertEquals("Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 60 : " + NULL_X,
            refusal("BEGIN INSERT INTO w VALUES (10); DELETE FROM w WHERE x = 1; INSERT INTO w SELECT a FROM src"
                + " ORDER BY k; END"));
        run("BEGIN INSERT INTO w VALUES (20); BEGIN INSERT INTO w SELECT a FROM src ORDER BY k; EXCEPTION WHEN OTHER"
            + " THEN INSERT INTO w VALUES (21); END; END", "COMMIT");
        final String changes = "1,DELETE | 4,INSERT | 10,INSERT | 20,INSERT | 21,INSERT";
        final String withFlags = "1,DELETE,false | 4,INSERT,false | 10,INSERT,false | 20,INSERT,false | 21,INSERT,false";
        final String appends = "4,INSERT | 10,INSERT | 20,INSERT | 21,INSERT";
        requireChanges(changes, withFlags, appends);
        requireRefreshed("2 | 3 | 4 | 10 | 20 | 21", changes);
        requireRecovered(parallelWrites, deferredApply, withFlags, appends);
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aRollbackLeavesNoChange(final boolean parallelWrites, final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        run("BEGIN", "INSERT INTO w VALUES (5)", "UPDATE w SET x = x + 100 WHERE x = 2", "DELETE FROM w WHERE x = 3",
            "MERGE INTO w USING src ON w.x = src.k WHEN MATCHED THEN UPDATE SET x = 50", "ROLLBACK");
        requireChanges("", "", "");
        run("BEGIN", "TRUNCATE TABLE w", "ROLLBACK");
        requireChanges("", "", "");
        run("BEGIN", "INSERT OVERWRITE INTO w VALUES (77)", "ROLLBACK");
        requireChanges("", "", "");
        assertEquals("", run(BACKLOG));
        requireRefreshed("1 | 2 | 3", "");
        // What is committed afterwards is listed from the rows as they were.
        run("UPDATE w SET x = x + 100 WHERE x = 2", "TRUNCATE TABLE w");
        requireChanges("1,DELETE | 2,DELETE | 3,DELETE", "1,DELETE,false | 2,DELETE,false | 3,DELETE,false", "");
        requireRefreshed("", "1,DELETE | 2,DELETE | 3,DELETE");
        requireRecovered(parallelWrites, deferredApply, "1,DELETE,false | 2,DELETE,false | 3,DELETE,false", "");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aRefusedCommitLeavesNoChange(final boolean parallelWrites, final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        run("CREATE HYBRID TABLE p (id INT PRIMARY KEY)",
            "CREATE HYBRID TABLE c (id INT PRIMARY KEY, pid INT, FOREIGN KEY (pid) REFERENCES p (id))",
            "INSERT INTO p VALUES (1), (2)", "CREATE STREAM cs ON TABLE c", "BEGIN", "INSERT INTO w VALUES (4)",
            "INSERT INTO c VALUES (12, 2)");
        // The parent row leaves before the transaction that names it commits.
        engine.executeQuery("DELETE FROM p WHERE id = 2", other);
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("COMMIT", session);
            }
        });
        assertEquals("Failed to commit transaction", refused.getMessage());
        assertEquals(C_KEY, refused.getCause().getMessage());
        requireChanges("", "", "");
        assertEquals("", run("SELECT id FROM cs"));
        assertEquals("1 | 2 | 3", run("SELECT x FROM w ORDER BY x"));
        assertEquals("", run("SELECT id FROM c"));
        requireRecovered(parallelWrites, deferredApply, "", "");
    }
}
