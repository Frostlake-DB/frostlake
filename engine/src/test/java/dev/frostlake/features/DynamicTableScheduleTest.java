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
import dev.frostlake.storage.ResultSet;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The task scheduler refreshes a dynamic table once its target lag has passed — since its last refresh, or since it
 * was created for one that never refreshed — and leaves a suspended table and a DOWNSTREAM one alone. The look is
 * judged at a given instant, so the test needs no clock of its own; the account's scheduler is not driven from a
 * test, so this runs on the embedded engine only.
 */
public class DynamicTableScheduleTest extends BaseDatabaseTest {

    @BeforeEach
    public void aSourceTable() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the scheduler is the engine's own");
        engine.execute("CREATE OR REPLACE TABLE src_sched (a INT)");
        engine.execute("INSERT INTO src_sched VALUES (1), (2)");
    }

    private void create(final String name, final String lag, final String initialize) {
        engine.execute("CREATE OR REPLACE DYNAMIC TABLE " + name + " TARGET_LAG = " + lag
            + " WAREHOUSE = COMPUTE_WH INITIALIZE = " + initialize + " AS SELECT a FROM src_sched");
    }

    private int refreshDueIn(final Duration later) {
        return engine.getTaskScheduler().refreshDueDynamicTables(Instant.now().plus(later));
    }

    private long rows(final String table) {
        final ResultSet rs = engine.executeQuery("SELECT COUNT(*) FROM " + table);
        return ((Number) rs.getRows().get(0).getValue(0)).longValue();
    }

    private void requireUninitialized(final String table) {
        final String refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT * FROM " + table);
            }
        }).getMessage();
        assertTrue(refused.contains("is not initialized"), refused);
    }

    @Test
    public void aTableThatNeverRefreshedRefreshesOnceItsLagHasPassed() {
        create("dt_hourly", "'1 hour'", "ON_SCHEDULE");
        assertEquals(0, refreshDueIn(Duration.ofMinutes(30)));
        requireUninitialized("dt_hourly");
        assertEquals(1, refreshDueIn(Duration.ofMinutes(61)));
        assertEquals(2L, rows("dt_hourly"));
        // Refreshed now, the table is due again an hour later, not before.
        assertEquals(0, refreshDueIn(Duration.ofMinutes(30)));
        engine.execute("INSERT INTO src_sched VALUES (3)");
        assertEquals(1, refreshDueIn(Duration.ofMinutes(61)));
        final ResultSet shown = engine.executeQuery("SHOW DYNAMIC TABLES LIKE 'DT_HOURLY'");
        assertEquals("3", String.valueOf(shown.getRows().get(0).getValue(shown.getColumnIndex("rows"))));
    }

    @Test
    public void aLagOfEveryUnitIsReadAsItIsKept() {
        final String[][] lags = {
            {"'90 seconds'", "90", "1 minute, 30 seconds"}, {"'5 minutes'", "300", "5 minutes"},
            {"'2 hours'", "7200", "2 hours"}, {"'3 days'", "259200", "3 days"},
            {"'93784 seconds'", "93784", "1 day, 2 hours, 3 minutes, 4 seconds"},
        };
        for (final String[] lag : lags) {
            create("dt_" + lag[1], lag[0], "ON_CREATE");
            final ResultSet shown = engine.executeQuery("SHOW DYNAMIC TABLES LIKE 'DT_" + lag[1] + "'");
            assertEquals(lag[2], shown.getRows().get(0).getValue(shown.getColumnIndex("target_lag")));
            final long seconds = Long.parseLong(lag[1]);
            assertEquals(0, refreshDueIn(Duration.ofSeconds(seconds - 60)), lag[0]);
            assertEquals(1, refreshDueIn(Duration.ofSeconds(seconds + 1)), lag[0]);
            final ResultSet history = engine.executeQuery("SELECT DISTINCT target_lag_sec FROM "
                + "TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'DT_" + lag[1] + "'))");
            engine.execute("DROP DYNAMIC TABLE dt_" + lag[1]);
            assertEquals(1, history.getRowCount());
            assertEquals(lag[1], String.valueOf(history.getRows().get(0).getValue(0)), lag[0]);
        }
    }

    @Test
    public void aSuspendedOrDownstreamTableWaits() {
        create("dt_down", "DOWNSTREAM", "ON_SCHEDULE");
        create("dt_paused", "'1 minute'", "ON_SCHEDULE");
        engine.execute("ALTER DYNAMIC TABLE dt_paused SUSPEND");
        assertEquals(0, refreshDueIn(Duration.ofDays(2)));
        requireUninitialized("dt_down");
        requireUninitialized("dt_paused");
        engine.execute("ALTER DYNAMIC TABLE dt_paused RESUME");
        assertEquals(1, refreshDueIn(Duration.ofMinutes(2)));
        assertEquals(2L, rows("dt_paused"));
    }
}
