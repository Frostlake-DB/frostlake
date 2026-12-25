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
package dev.frostlake.query;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.TableStorage;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a statement's filter compares a column of a dynamic table or a view with is held against the column's least
 * and greatest value, which are read from the rows once for as long as the rows stand, and not at all where a row the
 * statement answered already tells.
 */
public class ColumnBoundsReadOnceTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "counts what the engine's own statistics read");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS cw");
        engine.execute("CREATE TABLE t (id INT, b BOOLEAN) ");
        engine.execute("INSERT INTO t SELECT SEQ4(), SEQ4() % 2 = 0 FROM TABLE(GENERATOR(ROWCOUNT => 3000))");
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = cw AS SELECT id, b FROM t");
        engine.execute("CREATE VIEW v AS SELECT * FROM dt");
    }

    private String cost(final String sql) {
        final long before = TableStorage.boundsRead();
        final int rows = engine.executeQuery(sql).getRowCount();
        return rows + " rows, bounds read " + (TableStorage.boundsRead() - before);
    }

    @Test
    public void aColumnIsReadOnceForARefresh() {
        assertEquals("1 rows, bounds read 1", cost("SELECT COUNT(*) FROM dt WHERE id < 4000"));
        assertEquals("1 rows, bounds read 0", cost("SELECT COUNT(*) FROM dt WHERE id < 4000"));
        assertEquals("1 rows, bounds read 0", cost("SELECT COUNT(*) FROM v WHERE id < 5000"));
        engine.execute("INSERT INTO t VALUES (9000, NULL)");
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        assertEquals("1 rows, bounds read 1", cost("SELECT COUNT(*) FROM dt WHERE id < 4000"));
    }

    @Test
    public void aRowAnsweredTellsWithoutReadingTheColumn() {
        assertEquals("3000 rows, bounds read 0", cost("SELECT id FROM dt WHERE id < 4000"));
        assertEquals("0 rows, bounds read 1", cost("SELECT id FROM dt WHERE id = 5000"));
    }
}
