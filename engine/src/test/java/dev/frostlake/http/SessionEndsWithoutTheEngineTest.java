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

package dev.frostlake.http;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.security.SessionDirectory;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a session ends by what ran in it. One whose requests only read, wrote rows, began and ended transactions and
 * changed the session itself holds nothing that goes with it, and ends without waiting for the engine: the engine's
 * count of the threads that asked for it does not move. One in which anything ran that may create an object - or
 * more different statements than are kept to judge - is read for what it holds as before, and what it created
 * TEMPORARY is dropped; a transaction left open is rolled back either way. Each case runs with sessions writing one
 * at a time and beside each other.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class SessionEndsWithoutTheEngineTest {

    private ConcurrentDatabaseEngine engine;
    private SessionContext keeper;
    private SessionContext session;
    private long number;

    private void start(final boolean parallelWrites) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new ConcurrentDatabaseEngine(config);
        keeper = engine.createSession();
        perform(keeper, "CREATE DATABASE d");
        perform(keeper, "USE SCHEMA d.PUBLIC");
        perform(keeper, "CREATE TABLE t (k INT, v VARCHAR)");
        perform(keeper, "INSERT INTO t VALUES (1, 'one')");
        perform(keeper, """
            CREATE PROCEDURE makes() RETURNS VARCHAR LANGUAGE SQL EXECUTE AS CALLER AS
            BEGIN CREATE TEMPORARY TABLE made_by_call (k INT); RETURN 'made'; END""");
        session = engine.createSession();
        perform(session, "USE SCHEMA d.PUBLIC");
        number = session.getSettings().getSessionNumber();
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private void perform(final SessionContext in, final String sql) {
        final ExecutionResult result = engine.execute(sql, in);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private String say(final SessionContext in, final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql, in).getRows()) {
            out.append(out.length() == 0 ? "" : " ;; ");
            for (int i = 0; i < row.size(); i++) {
                out.append(i == 0 ? "" : "|").append(row.getValue(i));
            }
        }
        return out.toString();
    }

    /** Ends the session and answers how many times the engine was asked for meanwhile. */
    private long asksToEnd() {
        final long before = engine.engineAsks();
        engine.endSession(session);
        return engine.engineAsks() - before;
    }

    private void assertGone() {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("SELECT 1", session);
            }
        });
        assertEquals(SessionDirectory.SESSION_GONE, refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSessionThatRanNothingEndsWithoutTheEngine(final boolean parallelWrites) {
        start(parallelWrites);
        final SessionContext idle = engine.createSession();
        final long before = engine.engineAsks();
        engine.endSession(idle);
        assertEquals(0L, engine.engineAsks() - before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSessionThatReadAndWroteRowsEndsWithoutTheEngine(final boolean parallelWrites) {
        start(parallelWrites);
        perform(session, "SELECT COUNT(*) FROM t");
        perform(session, "SHOW TABLES IN SCHEMA d.PUBLIC");
        perform(session, "DESCRIBE TABLE t");
        perform(session, "SET marker = 'm'");
        perform(session, "ALTER SESSION SET QUERY_TAG = 'tagged'");
        perform(session, "INSERT INTO t VALUES (2, 'two')");
        perform(session, "INSERT INTO t SELECT k + 10, v FROM t");
        perform(session, "UPDATE t SET v = 'changed' WHERE k = 2");
        perform(session, "DELETE FROM t WHERE k = 12");
        perform(session, "MERGE INTO t USING (SELECT 30 AS k) s ON t.k = s.k WHEN NOT MATCHED THEN INSERT (k, v)"
            + " VALUES (s.k, 'merged')");
        perform(session, "BEGIN");
        perform(session, "INSERT INTO t VALUES (40, 'in a transaction')");
        perform(session, "COMMIT");
        perform(session, "BEGIN");
        perform(session, "INSERT INTO t VALUES (50, 'rolled back')");
        perform(session, "ROLLBACK");
        perform(session, "USE SCHEMA d.INFORMATION_SCHEMA");

        assertEquals(0L, asksToEnd(), "nothing that ran in the session could create what goes with it");

        assertGone();
        assertEquals("1|one ;; 2|changed ;; 11|one ;; 30|merged ;; 40|in a transaction",
            say(keeper, "SELECT k, v FROM t ORDER BY k"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementSentManyTimesIsJudgedOnce(final boolean parallelWrites) {
        start(parallelWrites);
        for (int i = 0; i < 40; i++) {
            perform(session, "INSERT INTO t SELECT MAX(k) + 1, 'again' FROM t");
        }

        assertEquals(0L, asksToEnd());

        assertEquals("41", say(keeper, "SELECT COUNT(*) FROM t"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSessionOfManyDifferentWritingStatementsIsReadForWhatItHolds(final boolean parallelWrites) {
        start(parallelWrites);
        for (int i = 0; i < 17; i++) {
            perform(session, "INSERT INTO t VALUES (" + (100 + i) + ", 'each its own text')");
        }

        assertEquals(1L, asksToEnd(), "only a few texts are kept to judge: past them the catalog tells");

        assertGone();
        assertEquals("18", say(keeper, "SELECT COUNT(*) FROM t"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTransactionLeftOpenIsRolledBackAndNothingElseIsReadFor(final boolean parallelWrites) {
        start(parallelWrites);
        perform(session, "BEGIN");
        perform(session, "INSERT INTO t VALUES (2, 'never committed')");
        assertEquals("1", say(keeper, "SELECT COUNT(*) FROM t"));

        assertEquals(1L, asksToEnd(), "the session's ROLLBACK is the one request its end runs");

        assertGone();
        assertEquals("1|one", say(keeper, "SELECT k, v FROM t ORDER BY k"));
        assertEquals("", say(keeper, "SHOW TRANSACTIONS IN ACCOUNT"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void whatASessionCreatedTemporaryIsDroppedAsItEnds(final boolean parallelWrites) {
        start(parallelWrites);
        perform(session, "CREATE TEMPORARY TABLE mine (k INT)");
        perform(session, "INSERT INTO mine VALUES (1)");
        assertTrue(engine.getEngine().holdsTemporaryObjectsOf(number));

        assertTrue(asksToEnd() > 0L, "the catalog is read for what the session created");

        assertFalse(engine.getEngine().holdsTemporaryObjectsOf(number));
        assertGone();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void whatAProcedureABlockOrARunTextCreatedTemporaryIsDroppedAsItsSessionEnds(
            final boolean parallelWrites) {
        for (final String creating : new String[] {
            "CALL makes()",
            "BEGIN CREATE TEMPORARY TABLE made_by_block (k INT); END",
            "EXECUTE IMMEDIATE 'CREATE TEMPORARY TABLE made_by_text (k INT)'",
            "CREATE TEMPORARY VIEW seen AS SELECT k FROM t",
            "CREATE TEMPORARY STAGE kept",
            "SELECT 1; CREATE TEMPORARY TABLE made_in_a_script (k INT)"}) {
            start(parallelWrites);
            perform(session, creating);
            assertTrue(engine.getEngine().holdsTemporaryObjectsOf(number), creating);

            assertTrue(asksToEnd() > 0L, creating);

            assertFalse(engine.getEngine().holdsTemporaryObjectsOf(number), creating);
            engine.shutdown();
            engine = null;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSessionThatDroppedWhatItCreatedIsStillReadFor(final boolean parallelWrites) {
        start(parallelWrites);
        perform(session, "CREATE TEMPORARY TABLE mine (k INT)");
        perform(session, "DROP TABLE mine");

        assertTrue(asksToEnd() > 0L, "what could create is not followed to what it left: the catalog tells");

        assertFalse(engine.getEngine().holdsTemporaryObjectsOf(number));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementThatFailedPartWayStillCounts(final boolean parallelWrites) {
        start(parallelWrites);
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("CREATE TEMPORARY TABLE half (k INT); SELECT * FROM no_such_table", session);
            }
        });
        assertTrue(engine.getEngine().holdsTemporaryObjectsOf(number));

        assertTrue(asksToEnd() > 0L);

        assertFalse(engine.getEngine().holdsTemporaryObjectsOf(number));
    }
}
