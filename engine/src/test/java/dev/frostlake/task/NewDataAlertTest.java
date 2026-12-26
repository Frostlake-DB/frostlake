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
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.AlertState;
import dev.frostlake.persistence.WriteAheadLog;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A started alert on new data is evaluated once rows were inserted into the table or the view its condition reads,
 * over those rows alone: the rows there when it was resumed, an update and a delete start nothing. Rows that miss the
 * condition are no evaluation ALERT_HISTORY lists.
 *
 * <p>The scheduler's round is run by the test, so nothing waits for its timer; the class is embedded-only.
 */
public class NewDataAlertTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE nd_db");
        engine.execute("USE SCHEMA nd_db.public");
        engine.execute("CREATE TABLE src (a INT, b VARCHAR) CHANGE_TRACKING = TRUE");
        engine.execute("CREATE TABLE log (what VARCHAR)");
        engine.execute("INSERT INTO src VALUES (100, 'there before')");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private void started(final String name, final String condition, final String action) {
        engine.execute("CREATE ALERT " + name + " WAREHOUSE = COMPUTE_WH IF (EXISTS (" + condition + ")) THEN "
            + action);
        engine.execute("ALTER ALERT " + name + " RESUME");
    }

    private void round() {
        engine.getTaskScheduler().sweepNewDataAlerts();
    }

    private List<String> rows(final String sql) {
        final ResultSet answer = engine.executeQuery(sql);
        final List<String> rows = new ArrayList<>();
        for (final Row row : answer.getRows()) {
            rows.add(String.valueOf(row.getValues()));
        }
        return rows;
    }

    private List<String> history() {
        return rows("SELECT name, state, scheduled_from FROM TABLE(INFORMATION_SCHEMA.ALERT_HISTORY()) "
            + "ORDER BY scheduled_time");
    }

    private int logged() {
        return engine.executeQuery("SELECT * FROM log").getRowCount();
    }

    @Test
    public void insertedRowsThatMeetTheConditionRunTheAction() {
        started("al", "SELECT * FROM src WHERE a > 10", "INSERT INTO log VALUES ('fired')");
        round();
        assertEquals(0, logged(), "the rows there when the alert was resumed are not new");
        engine.execute("INSERT INTO src VALUES (5, 'low')");
        round();
        assertEquals(0, logged(), "the old row meets the condition, the new one does not");
        assertEquals(Collections.<String>emptyList(), history());
        engine.execute("INSERT INTO src VALUES (11, 'high')");
        round();
        assertEquals(1, logged());
        assertEquals(Arrays.asList("[AL, TRIGGERED, TRIGGER]"), history());
        round();
        assertEquals(1, logged(), "the rows were read");
        engine.execute("INSERT INTO src VALUES (12, 'high')");
        round();
        assertEquals(2, logged());
    }

    @Test
    public void eachInsertingStatementIsEvaluatedByItself() {
        started("al", "SELECT COUNT(*) AS n FROM src HAVING COUNT(*) = 2", "INSERT INTO log SELECT COUNT(*) FROM src");
        engine.execute("INSERT INTO src VALUES (1, 'a'), (2, 'a')");
        engine.execute("INSERT INTO src VALUES (3, 'b')");
        engine.execute("UPDATE src SET a = a + 1");
        engine.execute("INSERT INTO src VALUES (4, 'c'), (5, 'c')");
        round();
        assertEquals(Arrays.asList("[AL, TRIGGERED, TRIGGER]", "[AL, TRIGGERED, TRIGGER]"), history(),
            "the statements of two rows each, and not the one of one row");
        assertEquals(Arrays.asList("[6]", "[6]"), rows("SELECT what FROM log"), "the action reads the table whole");
        round();
        assertEquals(2, history().size(), "every row was read");
    }

    @Test
    public void eachStatementUnderAViewThatJoinsIsEvaluatedByItself() {
        engine.execute("CREATE TABLE names (a INT, n VARCHAR) CHANGE_TRACKING = TRUE");
        engine.execute("INSERT INTO names VALUES (1, 'one'), (2, 'two'), (3, 'three')");
        engine.execute("CREATE VIEW j CHANGE_TRACKING = TRUE AS SELECT names.n FROM src JOIN names ON src.a = names.a");
        started("al", "SELECT COUNT(*) AS n FROM j HAVING COUNT(*) = 1", "INSERT INTO log VALUES ('fired')");
        engine.execute("INSERT INTO src VALUES (1, 'x')");
        engine.execute("INSERT INTO src VALUES (9, 'x')");
        engine.execute("INSERT INTO src VALUES (2, 'x')");
        round();
        assertEquals(2, logged(), "one joined row each, and none for the row that joins nothing");
        round();
        assertEquals(2, logged());
    }

    @Test
    public void anActionThatFeedsItsOwnAlertEndsTheRound() {
        started("al", "SELECT * FROM src WHERE a > 10", "INSERT INTO src VALUES (11, 'again')");
        engine.execute("INSERT INTO src VALUES (12, 'x')");
        round();
        assertEquals(1, history().size());
        round();
        assertEquals(2, history().size());
    }

    @Test
    public void anUpdateAndADeleteAreNoNewRows() {
        started("al", "SELECT * FROM src", "INSERT INTO log VALUES ('fired')");
        engine.execute("UPDATE src SET a = 200");
        engine.execute("DELETE FROM src");
        round();
        assertEquals(0, logged());
        assertEquals(Collections.<String>emptyList(), history());
    }

    @Test
    public void rowsOfAnOpenTransactionAreNewOnceItCommits() {
        started("al", "SELECT * FROM src", "INSERT INTO log VALUES ('fired')");
        engine.execute("BEGIN");
        engine.execute("INSERT INTO src VALUES (1, 'x')");
        engine.execute("ROLLBACK");
        round();
        assertEquals(0, logged());
        engine.execute("BEGIN");
        engine.execute("INSERT INTO src VALUES (1, 'x')");
        engine.execute("COMMIT");
        round();
        assertEquals(1, logged());
    }

    @Test
    public void anotherTableOfTheConditionIsReadWhole() {
        engine.execute("CREATE TABLE limits (lowest INT)");
        engine.execute("INSERT INTO limits VALUES (50)");
        started("al", "SELECT x.a FROM (SELECT * FROM nd_db.public.src) x WHERE x.a > (SELECT MAX(lowest) FROM limits)",
            "INSERT INTO log VALUES ('fired')");
        engine.execute("INSERT INTO src VALUES (49, 'x')");
        round();
        assertEquals(0, logged());
        engine.execute("INSERT INTO src VALUES (51, 'x')");
        round();
        assertEquals(1, logged());
    }

    @Test
    public void rowsNewInAViewAreNewData() {
        engine.execute("CREATE VIEW v CHANGE_TRACKING = TRUE AS SELECT a FROM src WHERE b = 'seen'");
        started("al", "SELECT * FROM v WHERE a > 1", "INSERT INTO log VALUES ('fired')");
        engine.execute("INSERT INTO src VALUES (5, 'hidden')");
        round();
        assertEquals(0, logged());
        engine.execute("INSERT INTO src VALUES (5, 'seen')");
        round();
        assertEquals(1, logged());
    }

    @Test
    public void aConditionWrittenAsATableOrAnIdentifierIsFollowed() {
        started("al1", "TABLE src", "INSERT INTO log VALUES ('one')");
        started("al2", "SELECT * FROM IDENTIFIER('src') WHERE a = 1", "INSERT INTO log VALUES ('two')");
        engine.execute("INSERT INTO src VALUES (1, 'x')");
        round();
        assertEquals(Arrays.asList("[one]", "[two]"), rows("SELECT what FROM log ORDER BY what"));
    }

    @Test
    public void aSuspendedAlertMissesTheRowsOfItsPause() {
        started("al", "SELECT * FROM src", "INSERT INTO log VALUES ('fired')");
        engine.execute("ALTER ALERT al SUSPEND");
        engine.execute("INSERT INTO src VALUES (1, 'x')");
        round();
        engine.execute("ALTER ALERT al RESUME");
        round();
        assertEquals(0, logged());
        engine.execute("INSERT INTO src VALUES (2, 'x')");
        round();
        assertEquals(1, logged());
    }

    @Test
    public void theAlertFollowsARenamedColumnListAndAReplacedTable() {
        started("al", "SELECT * FROM src WHERE a > 10", "INSERT INTO log VALUES ('fired')");
        engine.execute("INSERT INTO src VALUES (11, 'x')");
        engine.execute("ALTER TABLE src ADD COLUMN c INT");
        round();
        assertEquals(1, logged());
        engine.execute("CREATE OR REPLACE TABLE src (a INT) CHANGE_TRACKING = TRUE");
        engine.execute("INSERT INTO src VALUES (12)");
        round();
        assertEquals(2, logged(), "every row of the new table is new");
        round();
        assertEquals(2, logged());
        engine.execute("INSERT INTO src VALUES (13)");
        round();
        assertEquals(3, logged());
    }

    /** The replay of the write-ahead log writes the rows again, and they are new to no alert. */
    @Test
    public void aRestartFiresForNoRowOfTheLog(@TempDir final Path dir, @TempDir final Path copy) throws IOException {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        engine.shutdown();
        engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE nd_db");
        engine.execute("USE SCHEMA nd_db.public");
        engine.execute("CREATE TABLE src (a INT) CHANGE_TRACKING = TRUE");
        engine.execute("CREATE TABLE log (what VARCHAR)");
        started("al", "SELECT * FROM src", "INSERT INTO log VALUES ('fired')");
        engine.execute("INSERT INTO src VALUES (1)");
        // With stages of its own the directory is not taken for a former version's, which copies the shared ones.
        Files.createDirectories(copy.resolve("stages"));
        // The log as a killed engine leaves it: no checkpoint of a shutdown stands in for the replay.
        Files.copy(WriteAheadLog.fileOf(dir.resolve("wal.log")), copy.resolve("wal.log"));
        engine.shutdown();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, copy.resolve("wal.log").toString());
        engine = new DatabaseEngine(config);
        // A restart starts no scheduler: the alert watches from when the application asks for it.
        engine.startTaskScheduler();
        engine.execute("USE SCHEMA nd_db.public");
        assertEquals(1, engine.executeQuery("SELECT * FROM src").getRowCount());
        round();
        assertEquals(0, logged());
        engine.execute("INSERT INTO src VALUES (2)");
        round();
        assertEquals(1, logged());
    }

    @Test
    public void anActionThatWritesTheWatchedTableDoesNotLoseItsRows() {
        started("al", "SELECT * FROM src WHERE a < 3", "INSERT INTO src SELECT MAX(a) + 1, 'again' FROM src WHERE a < 100");
        engine.execute("INSERT INTO src VALUES (1, 'x')");
        round();
        round();
        round();
        assertEquals(Arrays.asList("[1]", "[2]", "[3]", "[100]"), rows("SELECT a FROM src ORDER BY a"));
    }

    @Test
    public void aTableWithoutChangeTrackingFailsTheCondition() {
        engine.execute("CREATE TABLE plain (a INT)");
        started("al", "SELECT * FROM plain", "INSERT INTO log VALUES ('fired')");
        engine.execute("INSERT INTO plain VALUES (1)");
        round();
        assertEquals(0, logged());
        assertEquals(Arrays.asList("[AL, CONDITION_FAILED, TRIGGER]"), history());
    }

    @Test
    public void failuresInARowSuspendTheAlertAndOneThatPassesCountsAfresh() {
        started("al", "SELECT 1 / a FROM src WHERE 1 / a < 5", "INSERT INTO log VALUES ('fired')");
        engine.execute("ALTER ALERT al SUSPEND");
        engine.execute("ALTER ALERT al SET SUSPEND_ALERT_AFTER_NUM_FAILURES = 2");
        engine.execute("ALTER ALERT al RESUME");
        final Alert alert = engine.getCatalog().getDatabase("ND_DB").getSchema("PUBLIC").getAlerts().get(0);
        engine.execute("INSERT INTO src VALUES (0, 'fails')");
        round();
        assertEquals(1, alert.getConsecutiveFailures());
        engine.execute("INSERT INTO src VALUES (-1, 'passes')");
        round();
        assertEquals(0, alert.getConsecutiveFailures());
        engine.execute("INSERT INTO src VALUES (0, 'fails')");
        round();
        assertEquals(AlertState.STARTED, alert.getState());
        engine.execute("INSERT INTO src VALUES (0, 'fails')");
        round();
        assertEquals(AlertState.SUSPENDED, alert.getState());
        assertNull(alert.getNewDataWatch(), "a suspended alert watches nothing");
    }

    private List<String> failures() {
        return rows("SELECT name, state, scheduled_from, sql_error_message FROM "
            + "TABLE(INFORMATION_SCHEMA.ALERT_HISTORY()) ORDER BY scheduled_time");
    }

    /**
     * An alert over a view no stream follows is evaluated when a table the view reads takes rows, and its condition
     * fails as a stream on the view is refused: it is not left unevaluated.
     */
    @Test
    public void aViewNoStreamFollowsFailsTheCondition() {
        engine.execute("CREATE VIEW lim AS SELECT a FROM src LIMIT 5");
        started("al", "SELECT * FROM lim", "INSERT INTO log VALUES ('fired')");
        round();
        assertEquals(Arrays.asList(), failures(), "nothing is new yet");
        engine.execute("INSERT INTO src VALUES (7, 'new')");
        round();
        assertEquals(0, logged());
        assertEquals(Arrays.asList("[AL, CONDITION_FAILED, TRIGGER, SQL compilation error: Change tracking is not "
            + "enabled or has been missing for the time range requested on table 'ND_DB.PUBLIC.LIM'.]"), failures());
        // The rows were read once: the next round has nothing new.
        round();
        assertEquals(1, failures().size());
    }

    /**
     * An alert whose condition names its table through a session variable watches the table the variable names in
     * the session that starts it. Its evaluations are sessions of their own, which have not got the variable: the
     * condition fails there, as that of an alert on a schedule does.
     */
    @Test
    public void aSourceNamedThroughASessionVariableFailsTheConditionInTheAlertsOwnSession() {
        engine.execute("SET nd_source = 'src'");
        started("al", "SELECT * FROM IDENTIFIER($nd_source)", "INSERT INTO log VALUES ('fired')");
        engine.execute("CREATE ALERT sched WAREHOUSE = COMPUTE_WH SCHEDULE = '60 MINUTE' IF (EXISTS ("
            + "SELECT * FROM IDENTIFIER($nd_source))) THEN INSERT INTO log VALUES ('fired')");
        round();
        assertEquals(Arrays.asList(), failures(), "nothing is new yet");
        engine.execute("INSERT INTO src VALUES (7, 'new')");
        round();
        engine.execute("EXECUTE ALERT sched");
        assertEquals(0, logged());
        final String unset = "SQL compilation error: error line 1 at position 25\n"
            + "Session variable '$ND_SOURCE' does not exist]";
        assertEquals(Arrays.asList("[AL, CONDITION_FAILED, TRIGGER, " + unset,
            "[SCHED, CONDITION_FAILED, EXECUTE ALERT, " + unset), failures());
    }
}
