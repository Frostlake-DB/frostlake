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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A statement that fails takes back exactly what it wrote, whichever way the engine applies DML: buffered until the
 * COMMIT, with sessions taking turns or writing in parallel, or applied at once. Outside a transaction nothing of it
 * is left; inside one the statements before it keep their changes and the transaction stays open; and the rows an
 * INSERT OVERWRITE or a TRUNCATE removed come back with the statement or the transaction that removed them.
 */
public class StatementUndoInEveryApplyModeTest {

    private static final String IN_X = "DML operation to table W failed on column X with error: ";
    private static final String NULL_X = IN_X + "NULL result in a non-nullable column";
    private static final String PARENT_KEY = "Foreign key constraint \"SYS_INDEX_C_FOREIGN_KEY_PID_P_ID\" was violated.";

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private SessionContext other;

    private void start(final boolean parallelWrites, final boolean deferredApply) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, String.valueOf(deferredApply));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        session = engine.createSession();
        other = engine.createSession();
        run("CREATE DATABASE d");
        run("USE d.PUBLIC");
        engine.execute("USE d.PUBLIC", other);
        run("CREATE TABLE w (x INT NOT NULL)");
        run("INSERT INTO w VALUES (1), (2), (3)");
        run("CREATE TABLE src (k INT, a INT)");
        run("INSERT INTO src VALUES (1, 2), (2, NULL)");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private void run(final String sql) {
        engine.execute(sql, session);
    }

    private String rows(final String query) {
        return rows(query, session);
    }

    private String rows(final String query, final SessionContext reader) {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery(query, reader).getRows()) {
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
                run(sql);
            }
        }, sql).getMessage();
    }

    private void requireRows(final String expected) {
        assertEquals(expected, rows("SELECT x FROM w ORDER BY x"));
        assertEquals(expected, rows("SELECT x FROM w ORDER BY x", other));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aStatementRefusedOutsideATransactionWritesNothing(final boolean parallelWrites,
                                                                  final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        // The table is emptied before the row that cannot be written is met.
        assertEquals(NULL_X, refusal("INSERT OVERWRITE INTO w SELECT a FROM src ORDER BY k"));
        requireRows("1 | 2 | 3");
        // The MERGE deletes row 2 and then fails on the row it cannot insert.
        assertEquals(NULL_X, refusal("MERGE INTO w USING (SELECT a FROM src ORDER BY k) q ON w.x = q.a"
            + " WHEN MATCHED THEN DELETE WHEN NOT MATCHED THEN INSERT (x) VALUES (q.a)"));
        requireRows("1 | 2 | 3");
        assertEquals(NULL_X, refusal("MERGE INTO w USING (SELECT a FROM src ORDER BY k) q ON w.x = q.a"
            + " WHEN MATCHED THEN UPDATE SET x = 20 WHEN NOT MATCHED THEN INSERT (x) VALUES (q.a)"));
        requireRows("1 | 2 | 3");
        assertEquals(IN_X + "Division by zero", refusal("UPDATE w SET x = 12 / (x - 3)"));
        assertEquals("Division by zero", refusal("DELETE FROM w WHERE 6 / (x - 3) > 0"));
        assertEquals(NULL_X, refusal("INSERT INTO w SELECT a FROM src ORDER BY k"));
        requireRows("1 | 2 | 3");
        // The session writes on as before.
        run("INSERT OVERWRITE INTO w VALUES (8), (9)");
        requireRows("8 | 9");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aRefusedOverwriteInATransactionLeavesWhatTheTransactionWrote(final boolean parallelWrites,
                                                                            final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("BEGIN");
        run("INSERT INTO w VALUES (4)");
        run("DELETE FROM w WHERE x = 1");
        assertEquals(NULL_X, refusal("INSERT OVERWRITE INTO w SELECT a FROM src ORDER BY k"));
        assertEquals("2 | 3 | 4", rows("SELECT x FROM w ORDER BY x"));
        run("INSERT OVERWRITE INTO w SELECT x * 10 FROM w");
        assertEquals("20 | 30 | 40", rows("SELECT x FROM w ORDER BY x"));
        assertEquals(NULL_X, refusal("INSERT OVERWRITE INTO w SELECT a FROM src ORDER BY k"));
        assertEquals("20 | 30 | 40", rows("SELECT x FROM w ORDER BY x"));
        run("COMMIT");
        requireRows("20 | 30 | 40");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aRollbackBringsBackTheRowsATruncateAndAnOverwriteRemoved(final boolean parallelWrites,
                                                                        final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("BEGIN");
        run("INSERT OVERWRITE INTO w VALUES (7)");
        assertEquals("7", rows("SELECT x FROM w ORDER BY x"));
        run("ROLLBACK");
        requireRows("1 | 2 | 3");
        run("BEGIN");
        run("TRUNCATE TABLE w");
        assertEquals("", rows("SELECT x FROM w ORDER BY x"));
        run("ROLLBACK");
        requireRows("1 | 2 | 3");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void theStatementsABlockCompletedStandWhenALaterOneFails(final boolean parallelWrites,
                                                                   final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("BEGIN");
        run("INSERT INTO w VALUES (9)");
        assertEquals("Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 60 : " + NULL_X,
            refusal("BEGIN INSERT INTO w VALUES (10); DELETE FROM w WHERE x = 1; INSERT INTO w SELECT a FROM src"
                + " ORDER BY k; END"));
        assertEquals("2 | 3 | 9 | 10", rows("SELECT x FROM w ORDER BY x"));
        run("COMMIT");
        requireRows("2 | 3 | 9 | 10");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aRefusedOverwriteOfAHybridParentLeavesItsRows(final boolean parallelWrites,
                                                             final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("CREATE HYBRID TABLE p (id INT PRIMARY KEY, v INT)");
        run("CREATE HYBRID TABLE c (id INT PRIMARY KEY, pid INT, FOREIGN KEY (pid) REFERENCES p (id))");
        run("INSERT INTO p VALUES (1, 10), (2, 20)");
        run("INSERT INTO c VALUES (11, 1)");
        // The rows written leave out a key a child row names.
        assertEquals(PARENT_KEY, refusal("INSERT OVERWRITE INTO p VALUES (5, 50)"));
        assertEquals("1,10 | 2,20", rows("SELECT id, v FROM p ORDER BY id", other));
        run("BEGIN");
        run("INSERT INTO p VALUES (3, 30)");
        assertEquals(PARENT_KEY, refusal("INSERT OVERWRITE INTO p VALUES (2, 21), (3, 31)"));
        assertEquals("1,10 | 2,20 | 3,30", rows("SELECT id, v FROM p ORDER BY id"));
        // One that keeps the key is taken.
        run("INSERT OVERWRITE INTO p VALUES (1, 11), (4, 40)");
        run("COMMIT");
        assertEquals("1,11 | 4,40", rows("SELECT id, v FROM p ORDER BY id", other));
        assertEquals("11,1", rows("SELECT id, pid FROM c", other));
    }
}
