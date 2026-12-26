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
import dev.frostlake.ExclusiveEngineLock;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The dynamic tables' sweep holds the engine alone once for each due table, for its refresh and those of the dynamic
 * tables it reads, and lets the statements that waited in before the next one. Due tables that read a common dynamic
 * table share a hold, so the table they share is read once in a sweep, as it is where the whole sweep is one hold;
 * and what the history tells of a sweep is what it told of that one hold.
 *
 * <p>The engine's lock is the test's own: it notes where the sweep stands behind the waiting statements, between
 * the refreshes the sweep tells of.
 */
public class DynamicTableSweepHoldsTest {

    private static final String SCHEDULED = "SELECT name || '/' || refresh_action FROM"
        + " TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY()) WHERE refresh_trigger = 'SCHEDULED'"
        + " ORDER BY refresh_start_time";

    private static final String SCHEDULED_BY_TABLE = "SELECT name || '/' || refresh_action FROM"
        + " TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY()) WHERE refresh_trigger = 'SCHEDULED'"
        + " ORDER BY name, refresh_start_time";

    private DatabaseEngine engine;
    /** The sweep's refreshes by table, and {@code wait} where it let the waiting statements in. */
    private final List<String> steps = new ArrayList<String>();

    @BeforeEach
    public void setUp() {
        engine = started(steps);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    /** An engine with three plain tables, whose sweeps note their steps. */
    private static DatabaseEngine started(final List<String> steps) {
        final DatabaseEngine engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE WAREHOUSE w");
        for (final String table : new String[] {"t1", "t2", "t3"}) {
            engine.execute("CREATE TABLE " + table + " (k INT)");
            engine.execute("INSERT INTO " + table + " VALUES (1), (2)");
        }
        engine.setExclusiveLock(new ExclusiveEngineLock() {
            @Override
            public boolean acquire() {
                return true;
            }

            @Override
            public void release() {
                // Nothing was taken.
            }

            @Override
            public boolean acquireShared() {
                return true;
            }

            @Override
            public void releaseShared() {
                // Nothing was taken.
            }

            @Override
            public boolean keepsStill() {
                return true;
            }

            @Override
            public boolean guardsCallers() {
                return false;
            }

            @Override
            public void standBehindWaiting() {
                steps.add("wait");
            }
        });
        engine.getTaskScheduler().listenToSweeps(new DynamicTableSweepListener() {
            @Override
            public void refreshed(final String database, final String schema, final String table) {
                steps.add(table);
            }
        });
        return engine;
    }

    private static void create(final DatabaseEngine engine, final String name, final String options,
                               final String query) {
        engine.execute("CREATE DYNAMIC TABLE " + name + " TARGET_LAG = " + options + " WAREHOUSE = w AS " + query);
    }

    private void create(final String name, final String options, final String query) {
        create(engine, name, options, query);
    }

    /** One round of the sweep, two hours from now: every table whose lag is an hour is due. */
    private static void sweep(final DatabaseEngine engine) {
        engine.getTaskScheduler().sweepDynamicTables(Instant.now().plus(Duration.ofHours(2)));
    }

    private List<String> stepsOfSweep() {
        steps.clear();
        sweep(engine);
        return new ArrayList<String>(steps);
    }

    private static List<String> rows(final DatabaseEngine engine, final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final List<String> out = new ArrayList<String>();
        for (final Row row : rs.getRows()) {
            final StringBuilder line = new StringBuilder();
            for (int i = 0; i < rs.getColumns().size(); i++) {
                line.append(i == 0 ? "" : "|").append(row.getValue(i));
            }
            out.add(line.toString());
        }
        return out;
    }

    private List<String> rows(final String sql) {
        return rows(engine, sql);
    }

    @Test
    public void dueTablesThatShareNothingAreRefreshedInHoldsOfTheirOwn() {
        create("a", "'1 hour'", "SELECT k FROM t1");
        create("b", "'1 hour'", "SELECT k FROM t2");
        create("c", "'1 hour'", "SELECT k FROM t3");
        engine.execute("INSERT INTO t2 VALUES (3)");
        assertEquals(Arrays.asList("A", "wait", "B", "wait", "C"), stepsOfSweep());
        assertEquals(Arrays.asList("A/NO_DATA", "B/INCREMENTAL", "C/NO_DATA"), rows(SCHEDULED));
        assertEquals(Arrays.asList("3"), rows("SELECT COUNT(*) FROM b"));
    }

    @Test
    public void aSweepThatFindsOneTableDueStandsBehindNobody() {
        create("a", "'1 hour'", "SELECT k FROM t1");
        create("later", "'1 day'", "SELECT k FROM t2");
        assertEquals(Arrays.asList("A"), stepsOfSweep());
    }

    @Test
    public void aTableAndTheTableItReadsAreRefreshedInOneHold() {
        create("up", "'1 hour'", "SELECT k FROM t1");
        create("down", "'1 hour'", "SELECT k + 1 AS k FROM up");
        create("other", "'1 hour'", "SELECT k FROM t2");
        engine.execute("INSERT INTO t1 VALUES (3)");
        assertEquals(Arrays.asList("OTHER", "wait", "DOWN", "UP"), stepsOfSweep());
        // The table read is refreshed before its reader and again for itself, which finds it as the first left it.
        assertEquals(Arrays.asList("OTHER/NO_DATA", "UP/INCREMENTAL", "DOWN/INCREMENTAL", "UP/NO_DATA"),
            rows(SCHEDULED));
        assertEquals(Arrays.asList("2", "3", "4"), rows("SELECT k FROM down ORDER BY 1"));
    }

    @Test
    public void aTableWhoseLagIsDownstreamIsRefreshedWithItsReader() {
        create("base", "DOWNSTREAM", "SELECT k FROM t1");
        create("reader", "'1 hour'", "SELECT k FROM base");
        create("other", "'1 hour'", "SELECT k FROM t2");
        engine.execute("INSERT INTO t1 VALUES (3)");
        assertEquals(Arrays.asList("OTHER", "wait", "READER"), stepsOfSweep());
        assertEquals(Arrays.asList("OTHER/NO_DATA", "BASE/INCREMENTAL", "READER/INCREMENTAL"), rows(SCHEDULED));
    }

    @Test
    public void twoDueTablesOverOneTableShareAHold() {
        create("base", "DOWNSTREAM", "SELECT k FROM t1");
        create("first_reader", "'1 hour'", "SELECT k FROM base");
        create("other", "'1 hour'", "SELECT k FROM t2");
        create("second_reader", "'1 hour'", "SELECT k * 2 AS k FROM base");
        engine.execute("INSERT INTO t1 VALUES (3)");
        assertEquals(Arrays.asList("OTHER", "wait", "FIRST_READER", "SECOND_READER"), stepsOfSweep());
        // The table both read is read once: the second reader's refresh finds it as the first one's left it.
        assertEquals(Arrays.asList("OTHER/NO_DATA", "BASE/INCREMENTAL", "FIRST_READER/INCREMENTAL", "BASE/NO_DATA",
            "SECOND_READER/INCREMENTAL"), rows(SCHEDULED));
    }

    @Test
    public void whatATableReadsIsLearnedFromItsFirstScheduledRefresh() {
        create("up", "'1 hour'", "SELECT k FROM t1");
        // Never refreshed, the reader has told nothing of what it reads yet.
        create("down", "'1 hour' INITIALIZE = ON_SCHEDULE", "SELECT k FROM up");
        assertEquals(Arrays.asList("DOWN", "wait", "UP"), stepsOfSweep());
        assertEquals(Arrays.asList("DOWN", "UP"), stepsOfSweep());
    }

    @Test
    public void aSweepTellsTheHistoryWhatOneHoldOfItAllTold() {
        final List<String> unused = new ArrayList<String>();
        final DatabaseEngine whole = started(unused);
        try {
            for (final DatabaseEngine each : new DatabaseEngine[] {engine, whole}) {
                create(each, "base", "DOWNSTREAM", "SELECT k FROM t1");
                create(each, "up", "'1 hour'", "SELECT k FROM base");
                create(each, "down", "'1 hour'", "SELECT k FROM up");
                create(each, "side", "'1 hour'", "SELECT k FROM base");
                create(each, "other", "'1 hour'", "SELECT k FROM t2");
                create(each, "late", "'1 hour' INITIALIZE = ON_SCHEDULE", "SELECT k FROM t3");
                each.execute("INSERT INTO t1 VALUES (3)");
                each.execute("INSERT INTO t2 VALUES (3)");
            }
            sweep(engine);
            // Every due table in the caller's hold, one after the other: the sweep before it took a hold for each.
            assertEquals(5, whole.getTaskScheduler().refreshDueDynamicTables(Instant.now().plus(Duration.ofHours(2))));
            // Each table's refreshes are the ones the one hold ran, in their order. The tables that read a common
            // table stand together in the sweep, where the one hold took every table as the catalog holds it.
            final List<String> told = rows(SCHEDULED_BY_TABLE);
            assertEquals(rows(whole, SCHEDULED_BY_TABLE), told);
            assertEquals(Arrays.asList("BASE/INCREMENTAL", "BASE/NO_DATA", "BASE/NO_DATA", "DOWN/INCREMENTAL",
                "LATE/INCREMENTAL", "OTHER/INCREMENTAL", "SIDE/INCREMENTAL", "UP/INCREMENTAL", "UP/NO_DATA"), told);
            assertEquals(Arrays.asList("OTHER/INCREMENTAL", "BASE/INCREMENTAL", "SIDE/INCREMENTAL", "BASE/NO_DATA",
                "UP/INCREMENTAL", "DOWN/INCREMENTAL", "LATE/INCREMENTAL", "BASE/NO_DATA", "UP/NO_DATA"),
                rows(whole, SCHEDULED));
            assertEquals(Arrays.asList("OTHER/INCREMENTAL", "BASE/INCREMENTAL", "SIDE/INCREMENTAL", "BASE/NO_DATA",
                "UP/INCREMENTAL", "DOWN/INCREMENTAL", "BASE/NO_DATA", "UP/NO_DATA", "LATE/INCREMENTAL"),
                rows(SCHEDULED));
            assertEquals(Arrays.asList("OTHER", "wait", "SIDE", "DOWN", "UP", "wait", "LATE"), steps);
        } finally {
            whole.shutdown();
        }
    }

    @Test
    public void aRefreshThatFailsLeavesTheOtherTablesTheirs() {
        create("a", "'1 hour'", "SELECT k FROM t1");
        create("b", "'1 hour'", "SELECT k FROM t2");
        create("c", "'1 hour'", "SELECT k FROM t3");
        engine.execute("DROP TABLE t2");
        engine.execute("INSERT INTO t3 VALUES (3)");
        assertEquals(Arrays.asList("A", "wait", "B", "wait", "C"), stepsOfSweep());
        assertEquals(Arrays.asList("A/NO_DATA", "C/INCREMENTAL"), rows(SCHEDULED));
        assertEquals(Arrays.asList("3"), rows("SELECT COUNT(*) FROM c"));
    }

    @Test
    public void aTableSuspendedSinceTheLookWaitsForALaterSweep() {
        create("a", "'1 hour'", "SELECT k FROM t1");
        create("b", "'1 hour'", "SELECT k FROM t2");
        final boolean[] done = new boolean[1];
        engine.getTaskScheduler().listenToSweeps(new DynamicTableSweepListener() {
            @Override
            public void refreshed(final String database, final String schema, final String table) {
                steps.add(table);
                if (steps.size() == 1 && !done[0]) {
                    // What a session's statement does between the two holds.
                    done[0] = true;
                    engine.execute("ALTER DYNAMIC TABLE d.public.b SUSPEND");
                }
            }
        });
        assertEquals(Arrays.asList("A", "wait"), stepsOfSweep());
        assertEquals(Arrays.asList("A/NO_DATA"), rows(SCHEDULED));
        engine.execute("ALTER DYNAMIC TABLE d.public.b RESUME");
        assertEquals(Arrays.asList("A", "wait", "B"), stepsOfSweep());
    }

    @Test
    public void aTableReplacedSinceTheLookWaitsForALaterSweep() {
        create("a", "'1 hour'", "SELECT k FROM t1");
        create("b", "'1 hour'", "SELECT k FROM t2");
        final boolean[] done = new boolean[1];
        engine.getTaskScheduler().listenToSweeps(new DynamicTableSweepListener() {
            @Override
            public void refreshed(final String database, final String schema, final String table) {
                steps.add(table);
                if (steps.size() == 1 && !done[0]) {
                    // What a session's statement does between the two holds.
                    done[0] = true;
                    engine.execute("CREATE OR REPLACE DYNAMIC TABLE d.public.b TARGET_LAG = '1 hour' WAREHOUSE = w"
                        + " AS SELECT k FROM d.public.t3");
                }
            }
        });
        // The table found due is gone; the one under its name is another table, due by its own clock.
        assertEquals(Arrays.asList("A", "wait"), stepsOfSweep());
        assertEquals(Arrays.asList("A/NO_DATA"), rows(SCHEDULED));
        assertEquals(Arrays.asList("A", "wait", "B"), stepsOfSweep());
    }
}
