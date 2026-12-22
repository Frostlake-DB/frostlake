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
 * What an open transaction did to its rows is what it commits, whatever came between: a MERGE that deletes rows the
 * transaction itself inserted deletes the ones it matched, a statement that fails takes back its own changes and
 * leaves the ones made before it, and the rows inserted, updated and deleted in a table follow it where another
 * session renames it before the COMMIT. Each case runs where a session's statements take turns and where they write
 * in parallel; the ones no statement fails in run where DML applies at once too.
 */
public class OpenTransactionRowChangesTest {

    /** How a refusal names the column whose value a statement could not write. */
    private static final String IN_X = "DML operation to table W failed on column X with error: ";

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
        run("CREATE TABLE t (x INT, v INT)");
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

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aMergeDeletesTheUncommittedRowsItMatched(final boolean parallelWrites, final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("BEGIN");
        run("INSERT INTO t VALUES (1, 10), (2, 20), (3, 30), (4, 40), (5, 50)");
        run("MERGE INTO t USING (SELECT 1 a UNION ALL SELECT 2 UNION ALL SELECT 4) q ON t.x = q.a"
            + " WHEN MATCHED THEN DELETE");
        assertEquals("3,30 | 5,50", rows("SELECT x, v FROM t ORDER BY x"));
        run("MERGE INTO t USING (SELECT 3 a) q ON t.x = q.a WHEN MATCHED THEN DELETE"
            + " WHEN NOT MATCHED THEN INSERT (x, v) VALUES (q.a, 0)");
        assertEquals("5,50", rows("SELECT x, v FROM t ORDER BY x"));
        run("COMMIT");
        assertEquals("5,50", rows("SELECT x, v FROM t ORDER BY x", other));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aFailedStatementLeavesTheDeletesMadeBeforeIt(final boolean parallelWrites,
                                                             final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("BEGIN");
        run("DELETE FROM w WHERE x = 1");
        // The MERGE deletes row 2 and then fails on the row it cannot insert.
        assertEquals(IN_X + "NULL result in a non-nullable column", refusal("MERGE INTO w USING (SELECT a FROM src"
            + " ORDER BY k) q ON w.x = q.a WHEN MATCHED THEN DELETE WHEN NOT MATCHED THEN INSERT (x) VALUES (q.a)"));
        assertEquals("2 | 3", rows("SELECT x FROM w ORDER BY x"));
        assertEquals(IN_X + "NULL result in a non-nullable column",
            refusal("INSERT OVERWRITE INTO w SELECT a FROM src ORDER BY k"));
        assertEquals("2 | 3", rows("SELECT x FROM w ORDER BY x"));
        assertEquals("Division by zero", refusal("DELETE FROM w WHERE 6 / (x - 3) > 0"));
        assertEquals("2 | 3", rows("SELECT x FROM w ORDER BY x"));
        assertEquals(IN_X + "Division by zero", refusal("UPDATE w SET x = 12 / (x - 3)"));
        assertEquals("2 | 3", rows("SELECT x FROM w ORDER BY x"));
        run("COMMIT");
        assertEquals("2 | 3", rows("SELECT x FROM w ORDER BY x", other));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aFailedStatementLeavesTheChangesToUncommittedRowsMadeBeforeIt(final boolean parallelWrites,
                                                                             final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("BEGIN");
        run("INSERT INTO w VALUES (4), (5), (6)");
        run("DELETE FROM w WHERE x = 5");
        run("UPDATE w SET x = 60 WHERE x = 6");
        assertEquals(IN_X + "Division by zero", refusal("UPDATE w SET x = 120 / (x - 60)"));
        assertEquals("Division by zero", refusal("DELETE FROM w WHERE 6 / (x - 60) > 0"));
        assertEquals("1 | 2 | 3 | 4 | 60", rows("SELECT x FROM w ORDER BY x"));
        run("COMMIT");
        assertEquals("1 | 2 | 3 | 4 | 60", rows("SELECT x FROM w ORDER BY x", other));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void theRowsChangedInATableFollowItWhereAnotherSessionRenamesIt(final boolean parallelWrites,
                                                                          final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("INSERT INTO t VALUES (1, 10), (2, 20), (3, 30)");
        run("BEGIN");
        run("DELETE FROM t WHERE x = 1");
        run("UPDATE t SET v = 21 WHERE x = 2");
        run("INSERT INTO t VALUES (4, 40)");
        engine.execute("ALTER TABLE t RENAME TO t2", other);
        run("COMMIT");
        assertEquals("2,21 | 3,30 | 4,40", rows("SELECT x, v FROM t2 ORDER BY x", other));
        assertEquals("2,21 | 3,30 | 4,40", rows("SELECT x, v FROM t2 ORDER BY x"));
    }
}
