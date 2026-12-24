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

import dev.frostlake.config.EngineConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A dynamic table's refresh by the change of its input computes with the engine let go: it looks holding the
 * engine, computes from the input's rows as the look found them while other sessions' statements run, and takes the
 * engine again to publish. The table then holds the refresh as of its look; what the input took meanwhile is the
 * next refresh's. Where what the computation relied on no longer stands - the table was refreshed, dropped or
 * replaced meanwhile, a column of its input changed - the computation is discarded and the table refreshed again.
 *
 * <p>Each case runs twice over the same statements: on an engine whose refreshes let the engine go, where the other
 * session's statements run while the refresh computes, and on one whose refreshes hold the engine, where they run
 * in the order the first engine must answer as. The two then hold the same rows, in the same order, the same
 * refresh history and the same stream. Engine internals - the computation is stopped by a listener - so the class
 * is embedded-only. Each case runs with sessions' statements one at a time and computed beside each other.
 */
public class DynamicTableRefreshComputesBesideTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = rb_wh REFRESH_MODE = INCREMENTAL AS ";
    private static final String LATEST = "SELECT id, k, v FROM src QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k"
        + " ORDER BY id DESC)";
    private static final String REFRESH = "ALTER DYNAMIC TABLE latest REFRESH";
    private static final String LATEST_ROWS = "SELECT id, k, v FROM latest ORDER BY id";
    private static final List<String> COMPUTED_AND_PUBLISHED = Arrays.asList("computing LATEST", "published LATEST");

    private RefreshBesideEngine beside;
    private RefreshBesideEngine holding;

    private void start(final boolean parallelWrites, final String... settings) {
        RefreshBesideEngine.assumeRefreshesAreNotAllChecked();
        beside = new RefreshBesideEngine(parallelWrites, true, settings);
        holding = new RefreshBesideEngine(parallelWrites, false, settings);
        both("CREATE TABLE src (id INT, k VARCHAR, v INT)");
        both("CREATE TABLE unrelated (n INT)");
        both("INSERT INTO src VALUES (1, 'a', 10), (2, 'a', 20), (3, 'b', 30)");
        both("CREATE DYNAMIC TABLE latest" + OPTIONS + LATEST);
        both("CREATE DYNAMIC TABLE positive" + OPTIONS + "SELECT id, k, v FROM src WHERE v > 0");
        both("CREATE STREAM latest_changes ON DYNAMIC TABLE latest");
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

    /** A statement of the refreshing session on both engines, which answer it alike. */
    private String both(final String sql) {
        final String answer = beside.say(sql);
        assertEquals(holding.say(sql), answer, sql);
        return answer;
    }

    /**
     * A refresh on both engines with the other session's statements beside its computation, or after it where the
     * refresh holds the engine: both answer alike.
     */
    private List<String> refreshBoth(final String table, final String computing, final String... meanwhile)
            throws InterruptedException {
        final List<String> answers = beside.refresh(table, computing, meanwhile);
        assertEquals(holding.refresh(table, computing, meanwhile), answers, "the refresh of " + table);
        return answers;
    }

    /** The two engines hold the same rows in the same order, the same refresh history and the same stream. */
    private void assertBothHoldTheSame() {
        for (final String read : Arrays.asList("SELECT * FROM latest", "SELECT * FROM positive",
                RefreshBesideEngine.HISTORY, "SELECT id, k, v, METADATA$ACTION, METADATA$ISUPDATE FROM latest_changes"
                + " ORDER BY id, METADATA$ACTION")) {
            assertEquals(holding.say(read), beside.say(read), read);
        }
        for (final String table : Arrays.asList("LATEST", "POSITIVE")) {
            assertEquals(holding.partitionSizes(table), beside.partitionSizes(table),
                "the rows each micro-partition of " + table + " holds");
        }
        assertEquals(Collections.emptyList(), holding.watch().events(),
            "with the switch off no refresh lets the engine go");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aQueryRunsAndAnInsertCommitsWhileTheRefreshComputes(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final String[] read = new String[4];
        beside.watch().during("LATEST", new Runnable() {
            @Override
            public void run() {
                // A query of the table reads the refresh before, whole; a query of the input reads its rows.
                read[0] = beside.sayOther(LATEST_ROWS);
                read[1] = beside.sayOther("SELECT COUNT(*) FROM src");
                read[2] = beside.sayOther("INSERT INTO src VALUES (6, 'a', 60)");
                read[3] = beside.sayOther("SELECT CURRENT_TIMESTAMP()::TIMESTAMP_NTZ");
            }
        });
        final String answer = RefreshBesideEngine.withoutDataTimestamp(beside.say(REFRESH));
        beside.watch().finish();
        assertEquals("2|a|20 ;; 3|b|30", read[0]);
        assertEquals("5", read[1]);
        assertEquals("1", read[2]);
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        // The refresh is of the input as its look found it: the row that came meanwhile is not in it.
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertEquals(RefreshBesideEngine.withoutDataTimestamp(holding.say(REFRESH)), answer);
        assertEquals("1", holding.sayOther("INSERT INTO src VALUES (6, 'a', 60)"));
        assertBothHoldTheSame();
        // The refresh started, and its data is as of, the look; it ended when it was published.
        assertEquals("true|true|true", beside.say("SELECT data_timestamp = refresh_start_time,"
            + " DATE_TRUNC('millisecond', refresh_start_time)::TIMESTAMP_NTZ <= '" + read[3] + "'::TIMESTAMP_NTZ, '"
            + read[3] + "'::TIMESTAMP_NTZ <= refresh_end_time::TIMESTAMP_NTZ"
            + " FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'RB_DB.PUBLIC.LATEST'))"
            + " WHERE refresh_trigger = 'MANUAL'"));
        // The next refresh starts where this one looked.
        beside.watch().clear();
        assertEquals(Arrays.asList("RB_DB.PUBLIC.LATEST|{\"insertedRows\":1,\"copiedRows\":2,\"deletedRows\":1}|1"),
            refreshBoth("latest", "LATEST"));
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("4|b|40 ;; 5|c|50 ;; 6|a|60", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
        assertEquals(2L, beside.table("LATEST").getRefreshesComputedBeside());
        assertEquals(0L, beside.table("LATEST").getRefreshesDiscarded());
        assertEquals("DELTA", beside.table("LATEST").getLastRefreshPath());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void rowsUpdatedDeletedAndCommittedWhileItComputesAreTheNextRefreshs(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        refreshBoth("latest", "LATEST", "UPDATE src SET v = v + 1 WHERE k = 'a'", "DELETE FROM src WHERE id = 5",
            "BEGIN", "INSERT INTO src VALUES (7, 'q', 70)", "COMMIT");
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
        refreshBoth("latest", "LATEST");
        assertEquals("2|a|21 ;; 4|b|40 ;; 7|q|70", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aWriterThatRollsBackWhileItComputesLeavesTheNextRefreshNothing(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        refreshBoth("latest", "LATEST", "BEGIN", "INSERT INTO src VALUES (7, 'q', 70)",
            "UPDATE src SET v = 0 WHERE k = 'a'", "ROLLBACK");
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertEquals(Arrays.asList("RB_DB.PUBLIC.LATEST|No new data|0"), refreshBoth("latest", "LATEST"));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTruncateOfTheInputWhileItComputesIsTheNextRefreshs(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        refreshBoth("latest", "LATEST", "TRUNCATE TABLE src");
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
        refreshBoth("latest", "LATEST");
        assertEquals("", beside.say(LATEST_ROWS));
        assertEquals("FULL: every row of the input was replaced", beside.table("LATEST").getLastRefreshPath());
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anInsertOverwriteOfTheInputWhileItComputesIsTheNextRefreshs(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        refreshBoth("latest", "LATEST", "INSERT OVERWRITE INTO src VALUES (9, 'z', 90)");
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
        refreshBoth("latest", "LATEST");
        assertEquals("9|z|90", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSettingOrASuspensionOfTheTableWhileItComputesKeepsAManualRefresh(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        refreshBoth("latest", "LATEST", "ALTER DYNAMIC TABLE latest SET TARGET_LAG = '2 hours'",
            "ALTER DYNAMIC TABLE latest SUSPEND");
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableDroppedWhileItComputesIsRefusedAsOneThatIsNotThere(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final List<String> answers = beside.refresh("latest", "LATEST", "DROP STREAM latest_changes",
            "DROP DYNAMIC TABLE latest");
        // As the statement sent after the DROP is refused.
        holding.sayOther("DROP STREAM latest_changes");
        holding.sayOther("DROP DYNAMIC TABLE latest");
        assertEquals(holding.say(REFRESH), answers.get(0));
        assertTrue(answers.get(0).startsWith("REFUSED "), answers.get(0));
        assertEquals(Arrays.asList("computing LATEST",
            "discarded LATEST: the table was dropped, replaced or moved"), beside.watch().events());
        assertEquals(holding.say(RefreshBesideEngine.HISTORY), beside.say(RefreshBesideEngine.HISTORY));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableReplacedWhileItComputesIsRefreshedAsTheNewTable(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final String replace = "CREATE OR REPLACE DYNAMIC TABLE latest" + OPTIONS
            + "SELECT id, k, v FROM src WHERE v >= 40 QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY id DESC)";
        final List<String> answers = beside.refresh("latest", "LATEST", "DROP STREAM latest_changes", replace);
        holding.sayOther("DROP STREAM latest_changes");
        holding.sayOther(replace);
        assertEquals(RefreshBesideEngine.withoutDataTimestamp(holding.say(REFRESH)), answers.get(0));
        assertEquals("RB_DB.PUBLIC.LATEST|No new data|0", answers.get(0));
        assertEquals(Arrays.asList("computing LATEST",
            "discarded LATEST: the table was dropped, replaced or moved"), beside.watch().events());
        assertEquals("4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertEquals(holding.say(RefreshBesideEngine.HISTORY), beside.say(RefreshBesideEngine.HISTORY));
        assertEquals(holding.say("SELECT * FROM latest"), beside.say("SELECT * FROM latest"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aColumnAddedToTheInputWhileItComputesDiscardsTheComputation(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final List<String> answers = beside.refresh("latest", "LATEST", "ALTER TABLE src ADD COLUMN extra INT",
            "INSERT INTO src VALUES (6, 'a', 60, 1)");
        // As the statements run in the order: the column, the row, the refresh.
        holding.sayOther("ALTER TABLE src ADD COLUMN extra INT");
        holding.sayOther("INSERT INTO src VALUES (6, 'a', 60, 1)");
        assertEquals(RefreshBesideEngine.withoutDataTimestamp(holding.say(REFRESH)), answers.get(0));
        assertEquals(Arrays.asList("computing LATEST",
            "discarded LATEST: a definition the query reads changed"), beside.watch().events());
        assertEquals("4|b|40 ;; 5|c|50 ;; 6|a|60", beside.say(LATEST_ROWS));
        assertEquals(holding.table("LATEST").getLastRefreshPath(), beside.table("LATEST").getLastRefreshPath());
        assertBothHoldTheSame();
        // The table follows the change of its input again from the next refresh.
        both("INSERT INTO src VALUES (7, 'b', 70, 2)");
        beside.watch().clear();
        refreshBoth("latest", "LATEST", "INSERT INTO src VALUES (8, 'c', 80, 3)");
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("5|c|50 ;; 6|a|60 ;; 7|b|70", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anInputReplacedWhileItComputesDiscardsTheComputation(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final String replace = "CREATE OR REPLACE TABLE src (id INT, k VARCHAR, v INT) CHANGE_TRACKING = TRUE";
        final List<String> answers = beside.refresh("latest", "LATEST", replace,
            "INSERT INTO src VALUES (8, 'h', 80)");
        holding.sayOther(replace);
        holding.sayOther("INSERT INTO src VALUES (8, 'h', 80)");
        assertEquals(RefreshBesideEngine.withoutDataTimestamp(holding.say(REFRESH)), answers.get(0));
        assertEquals(Arrays.asList("computing LATEST", "discarded LATEST: a definition the query reads changed"), beside.watch().events());
        assertEquals(1L, beside.table("LATEST").getRefreshesDiscarded());
        assertEquals("8|h|80", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anInputDroppedWhileItComputesFailsTheRefreshAsOneSentAfterTheDrop(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final List<String> answers = beside.refresh("latest", "LATEST", "DROP TABLE src");
        holding.sayOther("DROP TABLE src");
        // The refusal names the moment the refresh's data would have been as of, which no two runs share.
        final String moment = "data_timestamp [0-9]+";
        assertEquals(holding.say(REFRESH).replaceAll(moment, "data_timestamp"),
            answers.get(0).replaceAll(moment, "data_timestamp"));
        assertTrue(answers.get(0).startsWith("REFUSED "), answers.get(0));
        assertTrue(answers.get(0).contains("Object 'RB_DB.PUBLIC.SRC' does not exist or not authorized."),
            answers.get(0));
        assertEquals(1L, beside.table("LATEST").getRefreshesDiscarded());
        // The table keeps the rows of its last refresh.
        assertEquals("2|a|20 ;; 3|b|30", beside.say(LATEST_ROWS));
        assertEquals(holding.say("SELECT * FROM latest"), beside.say("SELECT * FROM latest"));
        assertEquals(holding.say(RefreshBesideEngine.HISTORY), beside.say(RefreshBesideEngine.HISTORY));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aParameterOfTheAccountSetWhileItComputesLeavesTheRefreshAsItBegan(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        both("CREATE TABLE stamped (id INT, at VARCHAR)");
        both("INSERT INTO stamped VALUES (1, '2026-01-01 00:00:00')");
        both("CREATE DYNAMIC TABLE zoned" + OPTIONS + "SELECT id, at::TIMESTAMP_LTZ::VARCHAR AS shown FROM stamped");
        both("INSERT INTO stamped VALUES (2, '2026-06-01 12:00:00')");
        beside.watch().clear();
        // A statement reads its session's zone and formats as it begins: the refresh computes under the ones it
        // began with, as a refresh that ended before the parameter was set.
        refreshBoth("zoned", "ZONED", "ALTER ACCOUNT SET TIMEZONE = 'Asia/Tokyo'");
        assertEquals(Arrays.asList("computing ZONED", "published ZONED"), beside.watch().events());
        assertEquals("1|2026-01-01 00:00:00.000 Z ;; 2|2026-06-01 12:00:00.000 Z",
            beside.say("SELECT id, shown FROM zoned ORDER BY id"));
        assertEquals(holding.say("SELECT * FROM zoned"), beside.say("SELECT * FROM zoned"));
        assertEquals(holding.table("ZONED").getLastRefreshPath(), beside.table("ZONED").getLastRefreshPath());
        assertEquals(holding.say(RefreshBesideEngine.HISTORY), beside.say(RefreshBesideEngine.HISTORY));
        // The refreshes after it agree on both engines too.
        both("INSERT INTO stamped VALUES (3, '2026-07-01 12:00:00')");
        refreshBoth("zoned", "ZONED");
        assertEquals(holding.say("SELECT * FROM zoned"), beside.say("SELECT * FROM zoned"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anotherSessionsRefreshWaitsForTheComputationAndFindsNothingNew(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final List<String> answers = refreshBoth("latest", "LATEST", REFRESH);
        assertEquals("RB_DB.PUBLIC.LATEST|{\"insertedRows\":2,\"copiedRows\":1,\"deletedRows\":1}|1",
            answers.get(0));
        assertEquals("RB_DB.PUBLIC.LATEST|No new data|0", answers.get(1));
        assertEquals(Arrays.asList("computing LATEST", "waiting LATEST", "published LATEST"),
            beside.watch().events());
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableBehindATableComputesFirstAndEachIsOfItsOwnLook(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        both("CREATE DYNAMIC TABLE doubled" + OPTIONS + "SELECT id, k, v * 2 AS w FROM latest");
        both("INSERT INTO src VALUES (6, 'a', 60)");
        beside.watch().clear();
        final List<String> chain = Arrays.asList("computing LATEST", "published LATEST", "computing DOUBLED",
            "published DOUBLED");
        // While the table read computes: its refresh, and the refresh of the table that reads it, are of the look.
        final List<String> answers = refreshBoth("doubled", "LATEST", "INSERT INTO src VALUES (7, 'b', 70)");
        assertTrue(answers.get(0).endsWith("|2"), answers.get(0));
        assertEquals(chain, beside.watch().events());
        assertEquals("4|b|40 ;; 5|c|50 ;; 6|a|60", beside.say(LATEST_ROWS));
        assertEquals("4|b|80 ;; 5|c|100 ;; 6|a|120", beside.say("SELECT id, k, w FROM doubled ORDER BY id"));
        assertEquals(holding.say("SELECT * FROM doubled"), beside.say("SELECT * FROM doubled"));
        assertBothHoldTheSame();
        // While the reading table computes: the table read holds the row already, the reading table gets it next.
        beside.watch().clear();
        refreshBoth("doubled", "DOUBLED", "INSERT INTO src VALUES (8, 'c', 80)");
        assertEquals(chain, beside.watch().events());
        assertEquals("5|c|50 ;; 6|a|60 ;; 7|b|70", beside.say(LATEST_ROWS));
        assertEquals("5|c|100 ;; 6|a|120 ;; 7|b|140", beside.say("SELECT id, k, w FROM doubled ORDER BY id"));
        refreshBoth("doubled", "DOUBLED");
        assertEquals("6|a|120 ;; 7|b|140 ;; 8|c|160", beside.say("SELECT id, k, w FROM doubled ORDER BY id"));
        assertEquals(holding.say("SELECT * FROM doubled"), beside.say("SELECT * FROM doubled"));
        assertEquals(holding.partitionSizes("DOUBLED"), beside.partitionSizes("DOUBLED"));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableReadByAJoinIsRefreshedHoldingTheEngine(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        both("CREATE TABLE names (k VARCHAR, name VARCHAR)");
        both("INSERT INTO names VALUES ('a', 'first'), ('b', 'second')");
        both("CREATE DYNAMIC TABLE named" + OPTIONS + "SELECT l.id, n.name FROM latest l JOIN names n ON n.k = l.k");
        both("INSERT INTO src VALUES (6, 'a', 60)");
        beside.watch().clear();
        // Everything the join reads is of one moment: neither it nor the table it reads lets the engine go.
        refreshBoth("named", "LATEST");
        assertEquals(Collections.emptyList(), beside.watch().events());
        assertEquals("4|second ;; 6|first", beside.say("SELECT id, name FROM named ORDER BY id"));
        assertEquals(holding.say("SELECT * FROM named"), beside.say("SELECT * FROM named"));
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableSwappedWhileItComputesIsRefreshedAsTheTableThatHasItsNameNow(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        both("CREATE DYNAMIC TABLE newest" + OPTIONS + "SELECT id, k, v FROM src WHERE v >= 30 QUALIFY 1 ="
            + " ROW_NUMBER() OVER (PARTITION BY k ORDER BY id DESC)");
        both("INSERT INTO src VALUES (6, 'a', 60)");
        beside.watch().clear();
        final String swap = "ALTER DYNAMIC TABLE latest SWAP WITH newest";
        final List<String> answers = beside.refresh("latest", "LATEST", swap);
        // As the swap, then the refresh.
        holding.sayOther(swap);
        assertEquals(RefreshBesideEngine.withoutDataTimestamp(holding.say(REFRESH)), answers.get(0));
        assertEquals(Arrays.asList("computing LATEST",
            "discarded LATEST: the table was dropped, replaced or moved"), beside.watch().events());
        assertEquals("4|b|40 ;; 5|c|50 ;; 6|a|60", beside.say(LATEST_ROWS));
        assertEquals("2|a|20 ;; 3|b|30", beside.say("SELECT id, k, v FROM newest ORDER BY id"));
        assertEquals(holding.say("SELECT * FROM newest"), beside.say("SELECT * FROM newest"));
        assertEquals(holding.say("SELECT * FROM latest"), beside.say("SELECT * FROM latest"));
        assertEquals(holding.say(RefreshBesideEngine.HISTORY), beside.say(RefreshBesideEngine.HISTORY));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTableThatReadsAViewIsRefreshedHoldingTheEngine(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        both("CREATE VIEW big AS SELECT id, k, v FROM src WHERE v >= 20");
        both("CREATE DYNAMIC TABLE over_view" + OPTIONS + "SELECT id, k, v FROM big");
        both("INSERT INTO src VALUES (6, 'a', 60)");
        beside.watch().clear();
        // A view is read by the table's whole query, of the rows as they stand: the refresh keeps the engine, and
        // a view redefined since its last refresh is read as it is defined now.
        refreshBoth("over_view", "OVER_VIEW");
        assertEquals("2|a|20 ;; 3|b|30 ;; 4|b|40 ;; 5|c|50 ;; 6|a|60",
            beside.say("SELECT id, k, v FROM over_view ORDER BY id"));
        both("CREATE OR REPLACE VIEW big AS SELECT id, k, v FROM src WHERE v >= 40");
        both("INSERT INTO src VALUES (7, 'b', 70)");
        refreshBoth("over_view", "OVER_VIEW");
        assertEquals(Collections.emptyList(), beside.watch().events());
        assertEquals("4|b|40 ;; 5|c|50 ;; 6|a|60 ;; 7|b|70", beside.say("SELECT id, k, v FROM over_view ORDER BY id"));
        assertEquals(holding.say("SELECT * FROM over_view"), beside.say("SELECT * FROM over_view"));
        assertEquals(0L, beside.table("OVER_VIEW").getRefreshesComputedBeside());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshCheckedAgainstItsWholeQueryIsCheckedAsOfTheRowsItPublishes(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites, EngineConfig.PROP_DYNAMIC_TABLES_VERIFY_DELTA, "true");
        // Nothing written meanwhile: computed with the engine let go, checked holding it, published.
        refreshBoth("latest", "LATEST", "INSERT INTO unrelated VALUES (1)");
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
        // The input written meanwhile: the whole query would answer other rows than the ones computed from, so
        // the refresh is computed again holding the engine, and checked.
        both("INSERT INTO src VALUES (6, 'a', 60)");
        beside.watch().clear();
        final List<String> answers = beside.refresh("latest", "LATEST", "INSERT INTO src VALUES (7, 'b', 70)");
        holding.sayOther("INSERT INTO src VALUES (7, 'b', 70)");
        assertEquals(RefreshBesideEngine.withoutDataTimestamp(holding.say(REFRESH)), answers.get(0));
        assertEquals(Arrays.asList("computing LATEST", "discarded LATEST: an input was written meanwhile, and the"
            + " refresh is checked against its whole query"), beside.watch().events());
        assertEquals("5|c|50 ;; 6|a|60 ;; 7|b|70", beside.say(LATEST_ROWS));
        assertEquals("DELTA", beside.table("LATEST").getLastRefreshPath());
        assertBothHoldTheSame();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshSentInAnOpenTransactionEndsItAndComputesWithTheEngineLetGo(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        both("BEGIN");
        both("INSERT INTO src VALUES (6, 'a', 60)");
        // The statement commits the session's transaction as it begins, as any DDL statement does: the refresh
        // reads the committed row, and holds no transaction while it computes.
        refreshBoth("latest", "LATEST", "INSERT INTO src VALUES (7, 'b', 70)");
        both("ROLLBACK");
        assertEquals(COMPUTED_AND_PUBLISHED, beside.watch().events());
        assertEquals("4|b|40 ;; 5|c|50 ;; 6|a|60", beside.say(LATEST_ROWS));
        assertBothHoldTheSame();
    }
}
