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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where DML applies at once ({@code transaction.deferredApply=false}), a ROLLBACK undoes the rows its transaction
 * wrote wherever other sessions' writes have moved them since, and a MERGE is undone, and holds its table, as every
 * other DML statement is and does.
 */
public class ImmediateApplyRollbackTest {

    private ConcurrentDatabaseEngine engine;
    private SessionContext first;
    private SessionContext second;

    @BeforeEach
    public void setUp() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, "false");
        engine = new ConcurrentDatabaseEngine(config);
        first = engine.createSession();
        second = engine.createSession();
        engine.execute("CREATE DATABASE d", first);
        engine.execute("USE d.PUBLIC", first);
        engine.execute("USE d.PUBLIC", second);
        engine.execute("CREATE TABLE t (k INT, v INT)", first);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private String rows() {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery("SELECT k, v FROM t ORDER BY k", first).getRows()) {
            text.append(text.length() > 0 ? " " : "").append(row.getValue(0)).append(':').append(row.getValue(1));
        }
        return text.toString();
    }

    @Test
    public void anInsertIsUndoneWhereItsRowStandsNow() {
        // Neither INSERT into an empty table takes its lock, so the two transactions write beside each other.
        engine.execute("BEGIN", first);
        engine.execute("INSERT INTO t VALUES (1, 1)", first);
        engine.execute("BEGIN", second);
        engine.execute("INSERT INTO t VALUES (2, 2)", second);
        engine.execute("ROLLBACK", first);
        engine.execute("COMMIT", second);
        engine.execute("INSERT INTO t VALUES (3, 3)", first);
        assertEquals("2:2 3:3", rows());
    }

    @Test
    public void anInsertIsUndoneAfterTheRowsBeforeItWent() {
        engine.execute("BEGIN", first);
        engine.execute("INSERT INTO t VALUES (1, 1)", first);
        engine.execute("BEGIN", second);
        engine.execute("INSERT INTO t VALUES (2, 2)", second);
        engine.execute("ROLLBACK", first);
        final SessionContext third = engine.createSession();
        engine.execute("INSERT INTO d.public.t VALUES (3, 3)", third);
        engine.execute("ROLLBACK", second);
        assertEquals("3:3", rows());
    }

    @Test
    public void severalChangesOfOneRowAreUndone() {
        engine.execute("INSERT INTO t VALUES (1, 1), (2, 2), (3, 3)", first);
        engine.execute("BEGIN", first);
        engine.execute("UPDATE t SET v = v * 10", first);
        engine.execute("DELETE FROM t WHERE k = 1", first);
        engine.execute("UPDATE t SET v = v + 1", first);
        engine.execute("INSERT INTO t VALUES (4, 4)", first);
        engine.execute("DELETE FROM t WHERE k > 2", first);
        engine.execute("ROLLBACK", first);
        assertEquals("1:1 2:2 3:3", rows());
    }

    private void merge(final SessionContext session) {
        engine.execute("MERGE INTO t USING (SELECT 1 AS k UNION ALL SELECT 2 UNION ALL SELECT 9) s ON t.k = s.k "
            + "WHEN MATCHED AND t.k = 1 THEN DELETE WHEN MATCHED THEN UPDATE SET v = 20 "
            + "WHEN NOT MATCHED THEN INSERT VALUES (s.k, 90)", session);
    }

    @Test
    public void aMergeIsUndone() {
        engine.execute("INSERT INTO t VALUES (1, 1), (2, 2), (3, 3)", first);
        engine.execute("BEGIN", first);
        merge(first);
        assertEquals("2:20 3:3 9:90", rows());
        engine.execute("ROLLBACK", first);
        assertEquals("1:1 2:2 3:3", rows());
    }

    @Test
    public void aMergeHoldsItsTable() {
        engine.execute("INSERT INTO t VALUES (1, 1), (2, 2), (3, 3)", first);
        engine.execute("BEGIN", first);
        merge(first);
        engine.execute("ALTER SESSION SET LOCK_TIMEOUT = 1", second);
        final String refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("UPDATE t SET v = 0 WHERE k = 3", second);
            }
        }).getMessage();
        assertTrue(refused.contains("has locked table 'T' in transaction"), refused);
        assertTrue(refused.contains("was aborted because waiting for this lock is limited to 1 seconds."), refused);
        engine.execute("COMMIT", first);
        engine.execute("UPDATE t SET v = 0 WHERE k = 3", second);
        assertEquals("2:20 3:0 9:90", rows());
    }
}
