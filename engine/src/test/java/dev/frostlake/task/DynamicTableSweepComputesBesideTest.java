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

import dev.frostlake.features.RefreshBesideEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The scheduler's sweep refreshes a due dynamic table as a session's ALTER … REFRESH does: a refresh by the change
 * of the input looks holding the engine, computes with the engine let go, and takes it again to publish. A table
 * suspended or dropped while its scheduled refresh computed is not refreshed; a later round judges it again.
 *
 * <p>Each case runs on an engine whose refreshes let the engine go and on one whose refreshes hold it, where the
 * other session's statements run in the order the first must answer as. The sweep runs on the test's thread, at an
 * instant past every lag. Embedded-only; each case runs in both lock modes.
 */
public class DynamicTableSweepComputesBesideTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = rb_wh REFRESH_MODE = INCREMENTAL AS ";
    private static final String LATEST_ROWS = "SELECT id, k, v FROM latest ORDER BY id";

    private RefreshBesideEngine beside;
    private RefreshBesideEngine holding;

    private void start(final boolean parallelWrites) {
        RefreshBesideEngine.assumeRefreshesAreNotAllChecked();
        beside = new RefreshBesideEngine(parallelWrites, true);
        holding = new RefreshBesideEngine(parallelWrites, false);
        both("CREATE TABLE src (id INT, k VARCHAR, v INT)");
        both("INSERT INTO src VALUES (1, 'a', 10), (2, 'a', 20), (3, 'b', 30)");
        both("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT id, k, v FROM src QUALIFY 1 = ROW_NUMBER() OVER"
            + " (PARTITION BY k ORDER BY id DESC)");
        both("INSERT INTO src VALUES (4, 'b', 40), (5, 'c', 50)");
    }

    @AfterEach
    public void tearDown() {
        if (beside != null) {
            beside.shutdown();
        }
        if (holding != null) {
            holding.shutdown();
        }
    }

    private void both(final String sql) {
        assertEquals(holding.say(sql), beside.say(sql), sql);
    }

    private static void sweep(final RefreshBesideEngine engine) {
        engine.concurrent().getEngine().getTaskScheduler().sweepDynamicTables(
            Instant.now().plus(Duration.ofHours(2)));
    }

    /** Sweeps the engine whose refreshes let the engine go, the other session's statements beside {@code table}. */
    private void sweepWhile(final String table, final String... meanwhile) throws InterruptedException {
        beside.watch().clear();
        beside.watch().during(table, new Runnable() {
            @Override
            public void run() {
                for (final String statement : meanwhile) {
                    beside.sayOther(statement);
                }
            }
        });
        sweep(beside);
        beside.watch().finish();
    }

    private void assertBothHoldTheSame() {
        for (final String read : Arrays.asList("SELECT * FROM latest", RefreshBesideEngine.HISTORY)) {
            assertEquals(holding.say(read), beside.say(read), read);
        }
        assertEquals(holding.partitionSizes("LATEST"), beside.partitionSizes("LATEST"));
        assertEquals(Collections.emptyList(), holding.watch().events());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aQueryRunsAndAnInsertCommitsWhileAScheduledRefreshComputes(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final String[] read = new String[2];
        beside.watch().during("LATEST", new Runnable() {
            @Override
            public void run() {
                read[0] = beside.sayOther(LATEST_ROWS);
                read[1] = beside.sayOther("INSERT INTO src VALUES (6, 'a', 60)");
            }
        });
        sweep(beside);
        beside.watch().finish();
        assertEquals("2|a|20 ;; 3|b|30", read[0]);
        assertEquals("1", read[1]);
        assertEquals(Arrays.asList("computing LATEST", "published LATEST"), beside.watch().events());
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        sweep(holding);
        holding.sayOther("INSERT INTO src VALUES (6, 'a', 60)");
        assertBothHoldTheSame();
        assertEquals("LATEST|SUCCEEDED|INCREMENTAL|SCHEDULED", beside.say("SELECT name, state, refresh_action,"
            + " refresh_trigger FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY()) WHERE"
            + " refresh_trigger = 'SCHEDULED'"));
        // The next round, once the lag has passed again, brings the row.
        beside.concurrent().getEngine().getTaskScheduler().sweepDynamicTables(Instant.now().plus(Duration.ofHours(4)));
        holding.concurrent().getEngine().getTaskScheduler().sweepDynamicTables(
            Instant.now().plus(Duration.ofHours(4)));
        assertEquals("4|b|40 ;; 5|c|50 ;; 6|a|60", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableSuspendedWhileItsScheduledRefreshComputesIsNotRefreshed(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        sweepWhile("LATEST", "ALTER DYNAMIC TABLE latest SUSPEND");
        assertEquals(Arrays.asList("computing LATEST", "discarded LATEST: the table was suspended meanwhile"),
            beside.watch().events());
        assertEquals("2|a|20 ;; 3|b|30", beside.say(LATEST_ROWS));
        // As a sweep after the suspension: it refreshes nothing, and records nothing.
        holding.sayOther("ALTER DYNAMIC TABLE latest SUSPEND");
        sweep(holding);
        assertBothHoldTheSame();
        both("ALTER DYNAMIC TABLE latest RESUME");
        sweepWhile("LATEST");
        sweep(holding);
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableDroppedWhileItsScheduledRefreshComputesEndsTheRefresh(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        both("CREATE TABLE other_src (n INT)");
        both("INSERT INTO other_src VALUES (1)");
        both("CREATE DYNAMIC TABLE other_dt" + OPTIONS + "SELECT n FROM other_src");
        both("INSERT INTO other_src VALUES (2)");
        sweepWhile("LATEST", "DROP DYNAMIC TABLE latest");
        holding.sayOther("DROP DYNAMIC TABLE latest");
        sweep(holding);
        // The other due table of the round is refreshed all the same.
        assertEquals("1 ;; 2", beside.say("SELECT n FROM other_dt ORDER BY n"));
        assertEquals(holding.say(RefreshBesideEngine.HISTORY), beside.say(RefreshBesideEngine.HISTORY));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableAndTheTableThatReadsItComputeOneAfterTheOtherInARound(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        both("CREATE DYNAMIC TABLE doubled" + OPTIONS + "SELECT id, k, v * 2 AS w FROM latest");
        both("INSERT INTO src VALUES (6, 'a', 60)");
        // Nothing written meanwhile: as a round that holds the engine.
        sweepWhile("LATEST", "SELECT 1");
        sweep(holding);
        assertEquals(Arrays.asList("computing LATEST", "published LATEST", "computing DOUBLED",
            "published DOUBLED"), beside.watch().events());
        assertEquals("4|b|80 ;; 5|c|100 ;; 6|a|120", beside.say("SELECT id, k, w FROM doubled ORDER BY id"));
        assertEquals(holding.say("SELECT * FROM doubled"), beside.say("SELECT * FROM doubled"));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRowThatComesWhileTheTableReadComputesIsReadByThatTablesNextRefreshOfTheRound(
            final boolean parallelWrites) throws InterruptedException {
        start(parallelWrites);
        both("CREATE DYNAMIC TABLE doubled" + OPTIONS + "SELECT id, k, v * 2 AS w FROM latest");
        both("INSERT INTO src VALUES (6, 'a', 60)");
        // The round takes the reading table first, as the catalog lists the two: its refresh refreshes the table
        // read, then itself, each of its own look. The round then refreshes the table read for itself, and that
        // refresh finds the row that came while the first one computed, where a round that holds the engine finds
        // nothing new.
        sweepWhile("LATEST", "INSERT INTO src VALUES (7, 'b', 70)");
        assertEquals(Arrays.asList("computing LATEST", "published LATEST", "computing DOUBLED", "published DOUBLED",
            "computing LATEST", "published LATEST"), beside.watch().events());
        assertEquals("5|c|50 ;; 6|a|60 ;; 7|b|70", beside.say(LATEST_ROWS));
        assertEquals("4|b|80 ;; 5|c|100 ;; 6|a|120", beside.say("SELECT id, k, w FROM doubled ORDER BY id"));
        assertEquals("LATEST|INCREMENTAL ;; DOUBLED|INCREMENTAL ;; LATEST|INCREMENTAL", beside.say(
            "SELECT name, refresh_action FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY()) WHERE"
            + " refresh_trigger = 'SCHEDULED' ORDER BY refresh_start_time"));
        // The reading table gets the row at its next refresh.
        beside.say("ALTER DYNAMIC TABLE doubled REFRESH");
        assertEquals("5|c|100 ;; 6|a|120 ;; 7|b|140", beside.say("SELECT id, k, w FROM doubled ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableSuspendedWhileAnEarlierRefreshOfTheHoldComputedIsNotRefreshedForItself(
            final boolean parallelWrites) throws InterruptedException {
        start(parallelWrites);
        both("CREATE DYNAMIC TABLE doubled" + OPTIONS + "SELECT id, k, v * 2 AS w FROM latest");
        both("INSERT INTO src VALUES (6, 'a', 60)");
        // The round takes the reading table first: its refresh refreshes the table read, suspended or not, as a
        // refresh of a table refreshes what it reads. The table read was due too when the round looked, and is
        // suspended by the time its own turn comes: the round does not refresh it for itself.
        sweepWhile("LATEST", "ALTER DYNAMIC TABLE latest SUSPEND");
        assertEquals(Arrays.asList("computing LATEST", "published LATEST", "computing DOUBLED",
            "published DOUBLED"), beside.watch().events());
        // As a round after the suspension.
        holding.sayOther("ALTER DYNAMIC TABLE latest SUSPEND");
        sweep(holding);
        assertEquals("4|b|80 ;; 5|c|100 ;; 6|a|120", beside.say("SELECT id, k, w FROM doubled ORDER BY id"));
        assertEquals(holding.say("SELECT * FROM doubled"), beside.say("SELECT * FROM doubled"));
        assertBothHoldTheSame();
    }
}
