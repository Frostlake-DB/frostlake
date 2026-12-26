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

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;

/**
 * Refreshes of a dynamic table that run one right after another start at different moments, so the refresh history
 * ordered by start time tells them in the order they ran.
 */
public class DynamicTableRefreshStartOrderTest extends BaseDatabaseTest {

    private static final int REFRESHES = 60;

    @Test
    void refreshesRunInARowStartAtDifferentMoments() {
        engine.execute("CREATE TABLE so_base (a INT)");
        engine.execute("INSERT INTO so_base VALUES (0)");
        engine.execute("CREATE DYNAMIC TABLE so_dt TARGET_LAG = '1 hour' WAREHOUSE = compute_wh REFRESH_MODE = FULL "
            + "AS SELECT a FROM so_base");
        for (int i = 1; i <= REFRESHES; i++) {
            if (i % 2 == 0) {
                engine.execute("INSERT INTO so_base VALUES (" + i + ")");
            }
            engine.execute("ALTER DYNAMIC TABLE so_dt REFRESH");
        }
        final ResultSet counts = engine.executeQuery("SELECT COUNT(*), COUNT(DISTINCT REFRESH_START_TIME), "
            + "COUNT_IF(REFRESH_END_TIME < REFRESH_START_TIME) FROM "
            + "TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'SO_DT', RESULT_LIMIT => 10000))");
        assertEquals(String.valueOf(REFRESHES + 1), String.valueOf(counts.getRows().get(0).getValue(0)));
        assertEquals(String.valueOf(REFRESHES + 1), String.valueOf(counts.getRows().get(0).getValue(1)));
        assertEquals("0", String.valueOf(counts.getRows().get(0).getValue(2)));
        final ResultSet actions = engine.executeQuery("SELECT REFRESH_ACTION FROM "
            + "TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'SO_DT', RESULT_LIMIT => 10000)) "
            + "ORDER BY REFRESH_START_TIME");
        for (int i = 1; i <= REFRESHES; i++) {
            assertEquals(i % 2 == 0 ? "FULL" : "NO_DATA", String.valueOf(actions.getRows().get(i).getValue(0)),
                "refresh " + i);
        }
    }
}
