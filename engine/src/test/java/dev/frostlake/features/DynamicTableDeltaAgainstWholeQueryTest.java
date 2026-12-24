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
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two engines take the same statements, one refreshing its dynamic tables by the change of their inputs and one
 * reading every table's query whole: after each refresh they answer alike - what the refresh statement tells, the
 * tables' rows in order, the refresh history's actions, statistics and changed inputs, the changes a stream over a
 * table read, and a table's rows before a refresh that has since replaced them.
 */
public class DynamicTableDeltaAgainstWholeQueryTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH REFRESH_MODE = INCREMENTAL AS ";
    private static final String HISTORY = "SELECT NAME, REFRESH_ACTION, REFRESH_TRIGGER, STATE,"
        + " STATISTICS:numInsertedRows, STATISTICS:numDeletedRows, STATISTICS:numCopiedRows,"
        + " STATISTICS:numAddedPartitions, STATISTICS:numRemovedPartitions, ARRAY_SIZE(INPUTS_WITH_CHANGED_DATA),"
        + " INPUTS_WITH_CHANGED_DATA[0]:statistics:numAddedPartitions,"
        + " INPUTS_WITH_CHANGED_DATA[0]:statistics:numRegisteredRows,"
        + " INPUTS_WITH_CHANGED_DATA[0]:statistics:numRemovedPartitions,"
        + " INPUTS_WITH_CHANGED_DATA[0]:statistics:numUnregisteredRows"
        + " FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY()) ORDER BY REFRESH_START_TIME, NAME";

    private DatabaseEngine byChange;
    private DatabaseEngine whole;

    private static DatabaseEngine engine(final boolean byChange) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DYNAMIC_TABLES_DELTA_REFRESH, String.valueOf(byChange));
        final DatabaseEngine engine = new DatabaseEngine(config);
        engine.executeQuery("CREATE DATABASE d");
        engine.executeQuery("USE SCHEMA d.PUBLIC");
        engine.executeQuery("CREATE TABLE raw (row_id INT, k VARCHAR, ord INT, v INT, items ARRAY)");
        return engine;
    }

    @AfterEach
    public void tearDown() {
        if (byChange != null) {
            byChange.shutdown();
        }
        if (whole != null) {
            whole.shutdown();
        }
    }

    private static List<String> rows(final DatabaseEngine engine, final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final List<String> out = new ArrayList<>();
        for (final Row row : rs.getRows()) {
            final StringBuilder line = new StringBuilder();
            for (final Object value : row.getValues()) {
                line.append(line.length() == 0 ? "" : "|").append(value == null ? "NULL"
                    : value.getClass().getSimpleName() + ":" + value);
            }
            out.add(line.toString());
        }
        return out;
    }

    /** Runs a statement on both engines and holds their answers against each other. */
    private List<String> both(final String sql, final String when) {
        final List<String> answered = rows(byChange, sql);
        assertEquals(rows(whole, sql), answered, sql + " " + when);
        return answered;
    }

    /** Refreshes a table on both engines: they tell the same statistics and count of tables refreshed. */
    private void refreshBoth(final String table, final String when) {
        final Row left = byChange.executeQuery("ALTER DYNAMIC TABLE " + table + " REFRESH").getRows().get(0);
        final Row right = whole.executeQuery("ALTER DYNAMIC TABLE " + table + " REFRESH").getRows().get(0);
        assertEquals(right.getValue(0) + "|" + right.getValue(1) + "|" + right.getValue(2),
            left.getValue(0) + "|" + left.getValue(1) + "|" + left.getValue(2), table + " " + when);
    }

    private void write(final String sql) {
        byChange.executeQuery(sql);
        whole.executeQuery(sql);
    }

    private static String values(final Random random, final int rowId) {
        return rowId + ", 'k" + random.nextInt(5) + "', " + random.nextInt(4) + ", " + random.nextInt(6)
            + ", ARRAY_CONSTRUCT(" + random.nextInt(3) + ", " + random.nextInt(3) + ")";
    }

    private void compare(final long seed) {
        final Random random = new Random(seed);
        byChange = engine(true);
        whole = engine(false);
        int nextRowId = 1;
        for (int i = 0; i < 10; i++) {
            write("INSERT INTO raw SELECT " + values(random, nextRowId++));
        }
        write("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT row_id, k, v, items FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY ord DESC)");
        write("CREATE DYNAMIC TABLE doubled" + OPTIONS + "SELECT k, v % 3 AS third FROM raw WHERE v <> 1");
        write("CREATE DYNAMIC TABLE flat" + OPTIONS
            + "SELECT l.k, e.value::INT AS item FROM latest l, LATERAL FLATTEN(input => l.items) e");
        write("CREATE STREAM latest_changes ON DYNAMIC TABLE latest");
        write("CREATE STREAM doubled_changes ON DYNAMIC TABLE doubled");
        write("CREATE STREAM flat_changes ON DYNAMIC TABLE flat");
        final List<List<String>> heldBefore = new ArrayList<>();
        final List<String> refreshOnChange = new ArrayList<>();
        final List<String> refreshOnWhole = new ArrayList<>();
        int refreshedByChange = 0;
        for (int round = 0; round < 30; round++) {
            final String when = "in round " + round + " of seed " + seed;
            final int kind = random.nextInt(10);
            if (kind < 4) {
                write("INSERT INTO raw SELECT " + values(random, nextRowId++) + " UNION ALL SELECT "
                    + values(random, nextRowId++));
            } else if (kind < 6) {
                write("UPDATE raw SET v = " + random.nextInt(6) + ", ord = " + random.nextInt(4)
                    + " WHERE row_id % 4 = " + random.nextInt(4));
            } else if (kind < 7) {
                write("UPDATE raw SET k = 'k" + random.nextInt(5) + "' WHERE row_id % 5 = " + random.nextInt(5));
            } else if (kind < 9) {
                write("DELETE FROM raw WHERE row_id % 6 = " + random.nextInt(6));
            }
            heldBefore.add(both("SELECT * FROM latest", when));
            refreshBoth("flat", when);
            refreshOnChange.add(String.valueOf(byChange.executeQuery("SELECT LAST_QUERY_ID()").getRows().get(0)
                .getValue(0)));
            refreshOnWhole.add(String.valueOf(whole.executeQuery("SELECT LAST_QUERY_ID()").getRows().get(0)
                .getValue(0)));
            refreshBoth("doubled", when);
            both("SELECT * FROM latest", when);
            both("SELECT * FROM doubled", when);
            both("SELECT * FROM flat", when);
            both(HISTORY, when);
            // What each stream reads of the refreshes so far, the rows' identities and all.
            both("SELECT * FROM latest_changes ORDER BY ALL", when);
            both("SELECT * FROM doubled_changes ORDER BY ALL", when);
            both("SELECT * FROM flat_changes ORDER BY ALL", when);
            if (round % 7 == 6) {
                // The streams move on.
                write("CREATE OR REPLACE TABLE taken AS SELECT k FROM latest_changes");
                write("CREATE OR REPLACE TABLE taken AS SELECT k FROM doubled_changes");
            }
            final DynamicTable latest = byChange.getCatalog().getDatabase("D").getSchema("PUBLIC")
                .getDynamicTable("LATEST");
            refreshedByChange += "DELTA".equals(latest.getLastRefreshPath()) ? 1 : 0;
            assertTrue(whole.getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable("LATEST")
                .getLastRefreshPath().matches("UNCHANGED|FULL: refreshing by change is switched off"), when);
        }
        assertTrue(refreshedByChange >= 15, "the first engine refreshed by change: " + refreshedByChange + " times");
        // A read before a refresh answers the rows the refresh replaced, on both engines.
        for (int round = 0; round < heldBefore.size(); round++) {
            assertEquals(heldBefore.get(round), rows(byChange, "SELECT * FROM latest BEFORE(STATEMENT => '"
                + refreshOnChange.get(round) + "')"), "before the refresh of round " + round + ", seed " + seed);
            assertEquals(heldBefore.get(round), rows(whole, "SELECT * FROM latest BEFORE(STATEMENT => '"
                + refreshOnWhole.get(round) + "')"), "before the refresh of round " + round + ", seed " + seed);
        }
        tearDown();
        byChange = null;
        whole = null;
    }

    @Test
    public void theTwoEnginesAnswerAlike() {
        for (long seed = 1; seed <= 5; seed++) {
            compare(seed);
        }
    }
}
