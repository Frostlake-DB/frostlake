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

package dev.frostlake.task;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.types.NumericType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A dynamic table whose scheduled refresh runs out of memory leaves the other due tables of the sweep to refresh, and
 * the next sweep to refresh it. A function of the test's own throws what an allocation that failed would throw.
 */
public class DynamicTableSweepErrorTest {

    private final AtomicBoolean exhausted = new AtomicBoolean();
    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.getFunctionRegistry().register(new BuiltInFunction("EXHAUSTED_WHEN_TOLD", NumericType.INTEGER) {
            @Override
            public Object evaluate(final List<Object> args) {
                if (exhausted.get()) {
                    throw new OutOfMemoryError("as if the heap were full");
                }
                return args.get(0);
            }

            @Override
            public int getMinArgCount() {
                return 1;
            }

            @Override
            public int getMaxArgCount() {
                return 1;
            }
        });
        engine.execute("CREATE DATABASE swe_db");
        engine.execute("USE SCHEMA swe_db.public");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS swe_wh");
        engine.execute("CREATE TABLE src (a INT)");
        engine.execute("INSERT INTO src VALUES (1)");
        engine.execute("CREATE DYNAMIC TABLE d1 TARGET_LAG = '1 minute' WAREHOUSE = swe_wh AS"
            + " SELECT EXHAUSTED_WHEN_TOLD(a) AS a FROM src");
        engine.execute("CREATE DYNAMIC TABLE d2 TARGET_LAG = '1 minute' WAREHOUSE = swe_wh AS SELECT a FROM src");
        engine.execute("CREATE DYNAMIC TABLE d3 TARGET_LAG = '1 minute' WAREHOUSE = swe_wh AS"
            + " SELECT EXHAUSTED_WHEN_TOLD(a) + 1 AS a FROM src");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private String counts() {
        return String.valueOf(engine.executeQuery("SELECT (SELECT COUNT(*) FROM d1), (SELECT COUNT(*) FROM d2),"
            + " (SELECT COUNT(*) FROM d3)").getRows().get(0).getValues());
    }

    @Test
    public void theOtherDueTablesRefreshAndTheNextSweepRefreshesIt() {
        engine.execute("INSERT INTO src VALUES (2)");
        assertEquals("[1, 1, 1]", counts());
        final Instant due = Instant.now().plus(Duration.ofHours(1));
        exhausted.set(true);
        engine.getTaskScheduler().sweepDynamicTables(due);
        exhausted.set(false);
        assertEquals("[1, 2, 1]", counts());
        engine.getTaskScheduler().sweepDynamicTables(due);
        assertEquals("[2, 2, 2]", counts());
    }
}
