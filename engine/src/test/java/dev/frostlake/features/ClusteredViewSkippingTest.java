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
package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.executor.operators.WhereOperator;
import dev.frostlake.storage.RowsProjectedOnRead;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A filter over a view whose body selects a clustered table's columns skips the chunks a filter over the table skips,
 * through views over views and renamed columns, and projects no row of them. Where the body computes, filters or is
 * under a policy every row is read.
 */
public class ClusteredViewSkippingTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "counts what the engine's own scan reads");
        engine.execute("CREATE TABLE t (id INT, k INT, v INT, s VARCHAR, z TIMESTAMP_LTZ) CLUSTER BY (k)");
        engine.execute("INSERT INTO t SELECT SEQ4(), FLOOR(SEQ4() / 1000), SEQ4() % 7, 's' || (SEQ4() % 3),"
            + " '2026-01-01 00:00:00 +0000'::TIMESTAMP_LTZ FROM TABLE(GENERATOR(ROWCOUNT => 10240))");
        engine.execute("CREATE VIEW plain AS SELECT * FROM t");
        engine.execute("CREATE VIEW renamed (label, tenant, id) AS SELECT s, k, id FROM plain");
        engine.execute("CREATE SECURE VIEW secured AS SELECT id, tenant AS k FROM renamed");
    }

    private String cost(final String sql) {
        final long skipped = ChunkSkipping.chunksSkipped();
        final long evaluated = WhereOperator.rowsEvaluated();
        final long projected = RowsProjectedOnRead.rowsProjected();
        final Object answer = engine.executeQuery(sql).getRows().get(0).getValues();
        return answer + " skipped=" + (ChunkSkipping.chunksSkipped() - skipped) + " rows="
            + (WhereOperator.rowsEvaluated() - evaluated) + " projected="
            + (RowsProjectedOnRead.rowsProjected() - projected);
    }

    @Test
    public void aViewOfColumnsIsReadThrough() {
        final String expected = "[1000, 3999] skipped=8 rows=2048 projected=";
        assertEquals(expected + 0, cost("SELECT COUNT(*), MAX(id) FROM plain WHERE k = 3"));
        // One row of marks tells the columns apart, and the rows of two chunks are projected, by each view.
        assertEquals(expected + 2049, cost("SELECT COUNT(*), MAX(id) FROM renamed WHERE tenant = 3"));
        // The filter reads two chunks; what an aggregate's statement records of itself counts the column's NULLs.
        assertEquals(expected + 10240,
            cost("SELECT COUNT(*), MAX(id) FROM renamed WHERE label IS NOT NULL AND tenant = 3"));
        assertEquals(expected + 4098, cost("SELECT COUNT(*), MAX(id) FROM secured WHERE k = 3"));
        assertEquals(expected + 4098,
            cost("WITH c AS (SELECT * FROM secured WHERE k = 3) SELECT COUNT(*), MAX(id) FROM c"));
        assertEquals("[0, null] skipped=10 rows=0 projected=1",
            cost("SELECT COUNT(*), MAX(id) FROM renamed WHERE tenant = 77"));
    }

    @Test
    public void aViewOverADynamicTableIsReadThrough() {
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS cw");
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = cw CLUSTER BY (k) AS SELECT id, k, v FROM t");
        engine.execute("CREATE VIEW over_dt AS SELECT v, k AS tenant, id FROM dt");
        assertEquals("[1000, 3999] skipped=8 rows=2048 projected=2049",
            cost("SELECT COUNT(*), MAX(id) FROM over_dt WHERE tenant = 3"));
    }

    @Test
    public void anyOtherBodyIsReadWhole() {
        engine.execute("CREATE VIEW computed AS SELECT id, k + 0 AS k FROM t");
        engine.execute("CREATE VIEW faulting AS SELECT id, k, 10 / v AS q FROM t");
        engine.execute("CREATE VIEW filtered AS SELECT id, k FROM t WHERE v <> 1");
        engine.execute("CREATE VIEW zoned AS SELECT id, k, z FROM t");
        assertEquals("[1000] skipped=0 rows=10240 projected=0", cost("SELECT COUNT(*) FROM computed WHERE k = 3"));
        final RuntimeException refused = assertThrows(RuntimeException.class,
            new Executable() {
                @Override
                public void execute() {
                    cost("SELECT COUNT(*) FROM faulting WHERE k = 3 AND q IS NOT NULL");
                }
            });
        assertEquals("Division by zero", refused.getMessage());
        assertEquals("[857] skipped=0 rows=19017 projected=0", cost("SELECT COUNT(*) FROM filtered WHERE k = 3"));
        assertEquals("[1000, 1] skipped=0 rows=10240 projected=0",
            cost("SELECT COUNT(*), COUNT(DISTINCT z) FROM zoned WHERE k = 3"));
    }

    @Test
    public void aPolicyIsAskedOfEveryRow() {
        engine.execute("CREATE ROW ACCESS POLICY rows_of AS (x INT) RETURNS BOOLEAN -> x <> 1");
        engine.execute("CREATE MASKING POLICY hidden AS (x INT) RETURNS INT -> 3");
        engine.execute("CREATE VIEW under_rows AS SELECT * FROM t");
        engine.execute("ALTER VIEW under_rows ADD ROW ACCESS POLICY rows_of ON (v)");
        engine.execute("CREATE VIEW under_mask AS SELECT * FROM t");
        engine.execute("ALTER VIEW under_mask MODIFY COLUMN k SET MASKING POLICY hidden");
        assertEquals("[857] skipped=0 rows=19017 projected=0", cost("SELECT COUNT(*) FROM under_rows WHERE k = 3"));
        assertEquals("[10240] skipped=0 rows=10240 projected=0", cost("SELECT COUNT(*) FROM under_mask WHERE k = 3"));
        engine.execute("ALTER TABLE t MODIFY COLUMN k SET MASKING POLICY hidden");
        assertEquals("[10240] skipped=0 rows=10240 projected=0", cost("SELECT COUNT(*) FROM renamed WHERE tenant = 3"));
    }

    @Test
    public void whatReadsTheWholeViewReadsEveryRow() {
        assertEquals(10240, engine.executeQuery("SELECT * FROM renamed").getRowCount());
        assertEquals("[s2, 10, 10238]", engine.executeQuery("SELECT * FROM renamed ORDER BY label DESC, id DESC LIMIT 1")
            .getRows().get(0).getValues().toString());
        assertEquals("[11]", engine.executeQuery("SELECT COUNT(DISTINCT tenant) FROM renamed").getRows().get(0).getValues()
            .toString());
        assertEquals("[10240]", engine.executeQuery("SELECT COUNT(*) FROM renamed a JOIN secured b ON a.id = b.id").getRows()
            .get(0).getValues().toString());
    }
}
