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
import dev.frostlake.storage.ColumnFactReader;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a transaction's own view of a table says for a plan ({@link TransactionWriteSet#viewFact}) is read from
 * the view once and kept until the view changes: each way the transaction's pending rows change, and a write to
 * the table's committed rows, makes the next asking read the view again, and nothing else does.
 */
public class WriteSetViewFactTest {

    private static final String TABLE = "VIEW_DB.PUBLIC.HELD";

    private DatabaseEngine engine;
    private TransactionWriteSet pending;
    private int reads;

    @BeforeEach
    public void createTheTable() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE view_db");
        run("USE SCHEMA view_db.PUBLIC");
        run("CREATE TABLE held (k INT)");
        run("INSERT INTO held VALUES (1), (2), (3)");
        pending = new TransactionWriteSet();
        reads = 0;
    }

    @AfterEach
    public void shutTheEngineDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private TableStorage storage() {
        return engine.getStorageEngine().getTableStorage(TABLE);
    }

    /** Counts the view's rows, and how often it is asked to. */
    private ColumnFactReader<Integer> counted() {
        return new ColumnFactReader<Integer>() {
            @Override
            public Integer read(final List<Row> rows) {
                reads++;
                return Integer.valueOf(rows.size());
            }
        };
    }

    /** Asserts how many rows the view holds, and that asking twice read it {@code readings} times. */
    private void assertView(final int rows, final int readings) {
        final int before = reads;
        assertEquals(Integer.valueOf(rows), pending.viewFact(TABLE, storage(), "rows", counted()));
        assertEquals(Integer.valueOf(rows), pending.viewFact(TABLE, storage(), "rows", counted()));
        assertEquals(readings, reads - before, "readings of the view");
    }

    @Test
    public void theViewIsReadOnceUntilAPendingRowChanges() {
        assertView(3, 1);
        assertView(3, 0);

        pending.recordInsert(TABLE, new Row(4));
        assertView(4, 1);
        pending.recordInsert(TABLE, new Row(5), false);
        assertView(5, 1);
        pending.setPendingInsert(TABLE, 1, new Row(50));
        assertView(5, 1);
        pending.removePendingInsert(TABLE, 1);
        assertView(4, 1);
        pending.recordUpdate(TABLE, storage().getRowId(0), new Row(10));
        assertView(4, 1);
        pending.recordDelete(TABLE, storage().getRowId(1));
        assertView(3, 1);
        assertView(3, 0);
    }

    @Test
    public void aTableEmptiedForgottenOrReshapedIsReadAgain() {
        pending.recordInsert(TABLE, new Row(4));
        assertView(4, 1);
        pending.appendColumnSlot(TABLE, 2, null);
        assertView(4, 1);
        pending.dropColumnSlot(TABLE, 1);
        assertView(4, 1);
        pending.recordTruncate(TABLE, storage().getRowIds());
        assertView(0, 1);
        pending.forgetEmptyTables();
        assertView(0, 1);
        pending.forgetTable(TABLE);
        assertView(3, 1);
        pending.recordInsert(TABLE, new Row(4));
        assertView(4, 1);
        pending.retarget(Collections.singletonMap(TABLE, "VIEW_DB.PUBLIC.MOVED"));
        assertView(3, 1);
        pending.clear();
        assertView(3, 1);
    }

    @Test
    public void aStatementUndoneAndASetPutBackAreReadAgain() {
        pending.recordInsert(TABLE, new Row(4));
        final TransactionWriteSet kept = pending.copy();
        final WriteSetSavepoint statement = pending.beginStatementSavepoint();
        pending.recordInsert(TABLE, new Row(5));
        assertView(5, 1);
        assertTrue(pending.rollbackToSavepoint(statement));
        assertView(4, 1);
        pending.recordDelete(TABLE, storage().getRowId(0));
        assertView(3, 1);
        pending.restoreFrom(kept);
        assertView(4, 1);
        assertView(4, 0);
    }

    @Test
    public void aWriteToTheCommittedRowsIsReadAgain() {
        pending.recordInsert(TABLE, new Row(4));
        assertView(4, 1);
        run("INSERT INTO held VALUES (9)");
        assertView(5, 1);
        run("DELETE FROM held WHERE k = 9");
        assertView(4, 1);
        assertView(4, 0);
    }

    @Test
    public void aFactReadWhileThePendingRowsChangeIsAnsweredAndNotKept() {
        final ColumnFactReader<Integer> changedBeside = new ColumnFactReader<Integer>() {
            @Override
            public Integer read(final List<Row> rows) {
                reads++;
                if (reads == 1) {
                    pending.recordInsert(TABLE, new Row(4));
                }
                return Integer.valueOf(rows.size());
            }
        };
        assertEquals(Integer.valueOf(3), pending.viewFact(TABLE, storage(), "rows", changedBeside));
        assertEquals(Integer.valueOf(4), pending.viewFact(TABLE, storage(), "rows", changedBeside));
        assertEquals(Integer.valueOf(4), pending.viewFact(TABLE, storage(), "rows", changedBeside));
        assertEquals(2, reads);
    }

    @Test
    public void eachTableAndEachQuestionIsKeptOnItsOwn() {
        run("CREATE TABLE other (k INT)");
        final String other = "VIEW_DB.PUBLIC.OTHER";
        final TableStorage otherRows = engine.getStorageEngine().getTableStorage(other);
        assertEquals(Integer.valueOf(3), pending.viewFact(TABLE, storage(), "rows", counted()));
        assertEquals(Integer.valueOf(0), pending.viewFact(other, otherRows, "rows", counted()));
        assertEquals(Integer.valueOf(3), pending.viewFact(TABLE, storage(), "rows again", counted()));
        assertEquals(3, reads);
        assertEquals(Integer.valueOf(3), pending.viewFact(TABLE, storage(), "rows", counted()));
        assertEquals(Integer.valueOf(0), pending.viewFact(other, otherRows, "rows", counted()));
        assertEquals(Integer.valueOf(3), pending.viewFact(TABLE, storage(), "rows again", counted()));
        assertEquals(3, reads);
    }
}
