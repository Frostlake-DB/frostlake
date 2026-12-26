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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.DynamicTable;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With {@code dynamicTables.verifyDelta} on, every refresh computed from the change of a table's input is computed
 * from the table's whole query too: a refresh whose two answers agree goes through as any other, and one whose
 * answers differ fails, tells the first difference, and leaves the table as it was.
 */
public class DynamicTableDeltaVerifiedTest {

    private DatabaseEngine engine;

    private void start(final boolean verified) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DYNAMIC_TABLES_VERIFY_DELTA, String.valueOf(verified));
        engine = new DatabaseEngine(config);
        engine.executeQuery("CREATE DATABASE d");
        engine.executeQuery("USE SCHEMA d.PUBLIC");
        engine.executeQuery("CREATE TABLE raw (row_id INT, k VARCHAR, v INT)");
        engine.executeQuery("INSERT INTO raw VALUES (1, 'a', 10), (2, 'b', 20)");
        engine.executeQuery("CREATE DYNAMIC TABLE latest TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH"
            + " REFRESH_MODE = INCREMENTAL AS SELECT row_id, k, v FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private DynamicTable latest() {
        return engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable("LATEST");
    }

    private String held() {
        return String.valueOf(engine.executeQuery("SELECT LISTAGG(row_id || ':' || v, ',') WITHIN GROUP"
            + " (ORDER BY row_id) FROM latest").getRows().get(0).getValue(0));
    }

    private String refresh() {
        return String.valueOf(engine.executeQuery("ALTER DYNAMIC TABLE latest REFRESH").getRows().get(0).getValue(1));
    }

    @Test
    public void aRefreshWhoseTwoAnswersAgreeGoesThrough() {
        start(true);
        engine.executeQuery("INSERT INTO raw VALUES (3, 'b', 30), (4, 'c', 40)");
        assertEquals("{\"insertedRows\":2,\"copiedRows\":1,\"deletedRows\":1}", refresh());
        assertEquals("DELTA", latest().getLastRefreshPath());
        assertEquals("1:10,3:30,4:40", held());
        engine.executeQuery("DELETE FROM raw WHERE row_id = 3");
        assertEquals("{\"insertedRows\":1,\"copiedRows\":2,\"deletedRows\":1}", refresh());
        assertEquals("DELTA", latest().getLastRefreshPath());
        assertEquals("1:10,2:20,4:40", held());
    }

    @Test
    public void aRefreshWhoseTwoAnswersDifferFailsAndLeavesTheTableAsItWas() {
        start(true);
        // A row the table holds is made another than its query answers: the change of the input leaves it alone.
        latest().lastRefresh().rowAt(0).set(2, Long.valueOf(999));
        engine.executeQuery("INSERT INTO raw VALUES (3, 'b', 30)");
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                refresh();
            }
        });
        assertEquals("SQL compilation error: Failed to refresh dynamic table with refresh_trigger MANUAL at"
            + " data_timestamp <N> because of the error: SQL compilation error: Target table failed to refresh:"
            + " Dynamic table 'D.PUBLIC.LATEST': the refresh by the change of its input differs from its query's"
            + " answer: row 0, column 3: Long 999 by change, Long 10 by the query",
            refused.getMessage().replaceFirst("data_timestamp [0-9]+", "data_timestamp <N>"));
        assertEquals("1:999,2:20", held());
        assertEquals("FULL: the table's first refresh", latest().getLastRefreshPath());
    }

    @Test
    public void withTheCheckOffTheSameRefreshGoesThrough() {
        start(false);
        latest().lastRefresh().rowAt(0).set(2, Long.valueOf(999));
        engine.executeQuery("INSERT INTO raw VALUES (3, 'b', 30)");
        assertEquals("{\"insertedRows\":1,\"copiedRows\":1,\"deletedRows\":1}", refresh());
        assertEquals("DELTA", latest().getLastRefreshPath());
        assertEquals("1:999,3:30", held());
    }
}
