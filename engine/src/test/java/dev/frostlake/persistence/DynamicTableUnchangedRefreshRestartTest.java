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
package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a dynamic table's query read at its last refresh is not saved with the engine's state: the first refresh after
 * a restart reads the query again, finds no new data by the rows it reads, and from then on a refresh whose inputs
 * did not change reads nothing.
 */
public class DynamicTableUnchangedRefreshRestartTest {

    @TempDir
    Path dir;

    private static String statistics(final DatabaseEngine engine) {
        final Row row = engine.executeQuery("ALTER DYNAMIC TABLE d.PUBLIC.dt REFRESH").getRows().get(0);
        return String.valueOf(row.getValue(1));
    }

    private static DynamicTable table(final DatabaseEngine engine) {
        return engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable("DT");
    }

    @Test
    public void theFirstRefreshAfterARestartReadsTheQueryAndTheNextDoesNot() throws Exception {
        final DatabaseEngine source = new DatabaseEngine();
        source.executeQuery("CREATE DATABASE d");
        source.executeQuery("CREATE TABLE d.PUBLIC.src (a INT, k VARCHAR)");
        source.executeQuery("INSERT INTO d.PUBLIC.src VALUES (1, 'x'), (2, 'x'), (3, 'y')");
        source.executeQuery("CREATE DYNAMIC TABLE d.PUBLIC.dt TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH"
            + " REFRESH_MODE = INCREMENTAL AS SELECT a, k FROM d.PUBLIC.src"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY a DESC)");
        assertEquals("No new data", statistics(source));
        source.checkpointStateTo(dir.resolve("state"));
        final DatabaseEngine restored = new DatabaseEngine();
        restored.restoreStateFrom(dir.resolve("state"));
        try {
            final long read = table(restored).getQueryReads();
            assertEquals("No new data", statistics(restored));
            assertEquals(read + 1, table(restored).getQueryReads());
            assertEquals("No new data", statistics(restored));
            assertEquals(read + 1, table(restored).getQueryReads());
            restored.executeQuery("INSERT INTO d.PUBLIC.src VALUES (4, 'y')");
            assertEquals("{\"insertedRows\":1,\"copiedRows\":1,\"deletedRows\":1}", statistics(restored));
            assertEquals(read + 2, table(restored).getQueryReads());
            assertEquals("2|4", restored.executeQuery("SELECT MIN(a) || '|' || MAX(a) FROM d.PUBLIC.dt").getRows()
                .get(0).getValue(0));
        } finally {
            restored.shutdown();
            source.shutdown();
        }
    }
}
