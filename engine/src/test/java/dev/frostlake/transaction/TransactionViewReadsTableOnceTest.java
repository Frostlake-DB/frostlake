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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A transaction that changed rows of a table reads the table's committed rows by one look at them, however many
 * there are, and its COMMIT writes them by one write for each kind of change: asked or written row by row, each row
 * would take the table's locks and note the statement's read again.
 */
public class TransactionViewReadsTableOnceTest {

    private static final String TABLE = "ONCE_DB.PUBLIC.T";
    private static final int ROWS = 5000;

    private DatabaseEngine engine;
    private final AtomicInteger looks = new AtomicInteger();
    private final AtomicInteger single = new AtomicInteger();

    @BeforeEach
    public void createTheTable() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE once_db");
        run("USE SCHEMA once_db.PUBLIC");
        run("CREATE TABLE t (k INT, v INT)");
        run("INSERT INTO t SELECT SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
    }

    @AfterEach
    public void shutTheEngineDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private String cell(final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValues());
    }

    private TableStorage storage() {
        return engine.getStorageEngine().getTableStorage(TABLE);
    }

    /** The table's rows in a storage that counts how it is read. */
    private TableStorage counting() {
        final TableStorage stored = storage();
        final TableStorage counting = new TableStorage(engine.getStorageEngine(), stored.metadata()) {
            @Override
            public TableRowsState rowsState() {
                looks.incrementAndGet();
                return super.rowsState();
            }

            @Override
            public Row getRow(final int index) {
                single.incrementAndGet();
                return super.getRow(index);
            }

            @Override
            public long getRowId(final int index) {
                single.incrementAndGet();
                return super.getRowId(index);
            }
        };
        counting.adopt(stored.scan(), stored.getRowIds());
        return counting;
    }

    @Test
    public void theViewIsReadByOneLookAtTheTable() {
        final TableStorage rows = counting();
        final TransactionWriteSet pending = new TransactionWriteSet();
        final long updated = rows.getRowId(7);
        final long deleted = rows.getRowId(4000);
        pending.recordUpdate(TABLE, updated, new Row(Long.valueOf(7), Long.valueOf(70)));
        pending.recordDelete(TABLE, deleted);
        pending.recordInsert(TABLE, new Row(Long.valueOf(-1), Long.valueOf(1)));
        looks.set(0);
        single.set(0);

        final List<Row> view = pending.overlayRows(TABLE, rows);
        assertEquals(ROWS, view.size());
        assertEquals("[7, 70]", view.get(7).getValues().toString());
        assertEquals("[4001, 0]", view.get(4000).getValues().toString());
        assertEquals("[-1, 1]", view.get(ROWS - 1).getValues().toString());
        assertEquals(1, looks.get());
        assertEquals(0, single.get(), "no row is asked for by itself");

        final List<Long> ids = new ArrayList<>();
        final List<Row> committed = pending.overlayCommitted(TABLE, rows, ids);
        assertEquals(ROWS - 1, committed.size());
        assertEquals(ROWS - 1, ids.size());
        assertEquals(updated, ids.get(7).longValue());
        assertEquals(2, looks.get());
        assertEquals(0, single.get());
    }

    @Test
    public void aCommitWritesATableOnceForEachKindOfChange() {
        run("CREATE STREAM s ON TABLE t");
        final long before = storage().metadata().getDataChangeCount();
        run("BEGIN");
        run("UPDATE t SET v = 1 WHERE k < 1000");
        run("UPDATE t SET v = v + 1 WHERE k < 500");
        run("DELETE FROM t WHERE k >= 4000");
        run("INSERT INTO t SELECT -1 - SEQ4(), 9 FROM TABLE(GENERATOR(ROWCOUNT => 300))");
        assertEquals("[4300, 4200]", cell("SELECT COUNT(*), SUM(v) FROM t"));
        run("COMMIT");
        assertEquals("[4300, 4200]", cell("SELECT COUNT(*), SUM(v) FROM t"));
        assertEquals("[1000, 2000, 1300]", cell("""
            SELECT COUNT_IF(METADATA$ISUPDATE AND METADATA$ACTION = 'INSERT'),
                COUNT_IF(METADATA$ACTION = 'DELETE'), COUNT_IF(METADATA$ACTION = 'INSERT') FROM s"""));
        assertEquals(3, storage().metadata().getDataChangeCount() - before,
            "one write for the updates, one for the deletes, one for the inserts");
    }
}
