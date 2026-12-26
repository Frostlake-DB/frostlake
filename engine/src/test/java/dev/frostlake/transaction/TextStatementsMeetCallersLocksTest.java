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
package dev.frostlake.transaction;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DirectConnection;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The statements of an EXECUTE IMMEDIATE text of several statements commit each at its own end, outside the
 * transaction the session has open, which goes on once the text has run. Such a statement meets the locks of that
 * transaction as it meets another session's: an update of a table the transaction wrote, a consuming read of a
 * stream it holds and a load of a file it loaded are refused as a deadlock, as nothing could let the lock go while
 * the text runs, and neither the transaction's change nor the text's is lost. What the transaction does not hold is
 * the text's to write.
 *
 * <p>Each case runs over a server's sessions and over in-process connections, with sessions' statements one at a
 * time and computed beside each other.
 */
public class TextStatementsMeetCallersLocksTest {

    private static final String MODES = """
        true,  false
        true,  true
        false, false
        false, true
        """;

    private DatabaseEngine engine;
    private ConcurrentDatabaseEngine wrapper;
    private SessionContext session;
    private DirectConnection connection;
    private Path dir;

    private void open(final boolean overHttp, final boolean parallelWrites) throws SQLException {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new DatabaseEngine(new EngineConfig(properties));
        if (overHttp) {
            wrapper = ConcurrentDatabaseEngine.sharing(engine);
            session = wrapper.createSession();
        } else {
            connection = new DirectConnection(engine);
        }
        say("CREATE DATABASE d");
        say("USE d.PUBLIC");
        say("ALTER SESSION SET MULTI_STATEMENT_COUNT = 0");
        say("CREATE TABLE t (id INT, v INT)");
        say("INSERT INTO t VALUES (1, 0)");
        say("CREATE TABLE other (v INT)");
    }

    @AfterEach
    public void tearDown() throws SQLException {
        if (connection != null) {
            connection.close();
        }
        if (wrapper != null) {
            wrapper.shutdown();
        }
        if (engine != null) {
            engine.shutdown();
        }
        if (dir != null) {
            delete(dir.toFile());
        }
    }

    private static void delete(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                delete(child);
            }
        }
        file.delete();
    }

    /** A statement's rows as {@code a|b ;; c|d}, or {@code REFUSED} and its refusal, the IDs masked. */
    private String say(final String sql) throws SQLException {
        final StringBuilder out = new StringBuilder();
        if (wrapper != null) {
            final ExecutionResult result;
            try {
                result = wrapper.execute(sql, session);
            } catch (final RuntimeException refused) {
                return masked("REFUSED " + refused.getMessage());
            }
            if (!result.isSuccess()) {
                return masked("REFUSED " + result.getErrorMessage());
            }
            if (!result.getResultSets().isEmpty()) {
                for (final Row row : result.getResultSets().get(0).getRows()) {
                    out.append(out.length() == 0 ? "" : " ;; ");
                    for (int i = 0; i < row.getValues().size(); i++) {
                        out.append(i == 0 ? "" : "|").append(row.getValue(i));
                    }
                }
            }
            return masked(out.toString());
        }
        try (Statement statement = connection.createStatement()) {
            if (statement.execute(sql)) {
                try (ResultSet rows = statement.getResultSet()) {
                    while (rows.next()) {
                        out.append(out.length() == 0 ? "" : " ;; ");
                        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                            out.append(i == 1 ? "" : "|").append(rows.getString(i));
                        }
                    }
                }
            }
            return masked(out.toString());
        } catch (final SQLException refused) {
            return masked("REFUSED " + refused.getMessage());
        }
    }

    private static String masked(final String text) {
        return text.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<QID>")
            .replaceAll("\\b\\d{19}\\b", "<TXN>");
    }

    private static String deadlock(final String kind, final String name) {
        return "Statement '<QID>' has locked " + kind + " '" + name + "' in transaction <TXN> and this lock has not"
            + " yet been released.\nYour statement '<QID>' was aborted because a deadlock with this lock was"
            + " detected.";
    }

    /** The refusal of a text's statement, worded as a text of several statements words a statement's failure. */
    private static String refusedInText(final String statement, final String kind, final String name) {
        return refusedInText(statement, 0, kind, name);
    }

    private static String refusedInText(final String statement, final int position, final String kind,
                                        final String name) {
        return "JavaScript execution error: Uncaught Execution of multiple statements failed on statement \""
            + statement + "\" (at line 1, position " + position + ").\n" + deadlock(kind, name)
            + " in SYSTEM$MULTISTMT at '    throw `Execution of multiple statements failed on statement {0} (at line"
            + " {1}, position {2}).`.replace('{1}', LINES[i])' position 4\nstackstrace: \nSYSTEM$MULTISTMT line: 10";
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void anUpdateOfATableTheTransactionWroteIsRefused(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        say("BEGIN");
        say("UPDATE t SET v = v + 1 WHERE id = 1");
        assertEquals("REFUSED " + refusedInText("UPDATE t SET v = v + 10 WHERE ...", "table", "T"),
            say("EXECUTE IMMEDIATE $$UPDATE t SET v = v + 10 WHERE id = 1; INSERT INTO other VALUES (1)$$"));
        // The transaction is as it was and goes on.
        assertEquals("open", say("SELECT IFF(CURRENT_TRANSACTION() IS NOT NULL, 'open', 'none')"));
        assertEquals("1", say("SELECT v FROM t"));
        say("UPDATE t SET v = v + 1 WHERE id = 1");
        say("COMMIT");
        assertEquals("2", say("SELECT v FROM t"));
        assertEquals("0", say("SELECT COUNT(*) FROM other"));
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void aTextABlockRunsIsRefusedAlike(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        say("BEGIN");
        say("UPDATE t SET v = v + 1 WHERE id = 1");
        assertEquals("caught: " + refusedInText("UPDATE t SET v = v + 10 WHERE ...", "table", "T"), say("""
            BEGIN
              EXECUTE IMMEDIATE $$UPDATE t SET v = v + 10 WHERE id = 1; INSERT INTO other VALUES (1)$$;
              RETURN 'ran';
            EXCEPTION WHEN OTHER THEN
              RETURN 'caught: ' || SQLERRM;
            END"""));
        say("COMMIT");
        assertEquals("1", say("SELECT v FROM t"));
        assertEquals("0", say("SELECT COUNT(*) FROM other"));
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void aTextAProcedureRunsIsRefusedAlike(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        say("""
            CREATE PROCEDURE p() RETURNS VARCHAR AS
            BEGIN
              EXECUTE IMMEDIATE $$INSERT INTO other VALUES (1); DELETE FROM t WHERE id = 1$$;
              RETURN 'ran';
            EXCEPTION WHEN OTHER THEN
              RETURN 'caught: ' || SQLERRM;
            END""");
        say("BEGIN");
        say("UPDATE t SET v = v + 1 WHERE id = 1");
        assertEquals("caught: " + refusedInText("DELETE FROM t WHERE id = 1", 30, "table", "T"), say("CALL p()"));
        say("ROLLBACK");
        assertEquals("0", say("SELECT v FROM t"));
        // The statement before the refused one had committed on its own.
        assertEquals("1", say("SELECT COUNT(*) FROM other"));
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void everyRowChangingStatementMeetsTheLock(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        say("BEGIN");
        say("UPDATE t SET v = v + 1 WHERE id = 1");
        assertEquals("REFUSED " + refusedInText("DELETE FROM t", "table", "T"),
            say("EXECUTE IMMEDIATE $$DELETE FROM t; SELECT 1$$"));
        assertEquals("REFUSED " + refusedInText("MERGE INTO t USING (SELECT 1 i...", "table", "T"),
            say("EXECUTE IMMEDIATE $$MERGE INTO t USING (SELECT 1 id) s ON t.id = s.id"
                + " WHEN MATCHED THEN UPDATE SET v = 50; SELECT 1$$"));
        assertEquals("REFUSED " + refusedInText("TRUNCATE TABLE t", "table", "T"),
            say("EXECUTE IMMEDIATE $$TRUNCATE TABLE t; SELECT 1$$"));
        // A transaction the text opens itself is no nearer to the one it runs beside.
        assertEquals("REFUSED " + refusedInText("UPDATE t SET v = 70", 19, "table", "T"),
            say("EXECUTE IMMEDIATE $$BEGIN TRANSACTION; UPDATE t SET v = 70; COMMIT$$"));
        say("COMMIT");
        assertEquals("1|1", say("SELECT id, v FROM t"));
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void aTemporaryTableTheTransactionWroteIsHeldToo(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        say("CREATE TEMPORARY TABLE mine (id INT, v INT)");
        say("INSERT INTO mine VALUES (1, 0)");
        say("BEGIN");
        say("UPDATE mine SET v = v + 1 WHERE id = 1");
        assertEquals("REFUSED " + refusedInText("UPDATE mine SET v = v + 10", "table", "MINE"),
            say("EXECUTE IMMEDIATE $$UPDATE mine SET v = v + 10; SELECT 1$$"));
        say("COMMIT");
        assertEquals("1", say("SELECT v FROM mine"));
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void aStreamTheTransactionReadIsHeld(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        say("CREATE STREAM s ON TABLE t");
        say("INSERT INTO t VALUES (2, 20)");
        say("BEGIN");
        say("INSERT INTO other SELECT v FROM s");
        assertEquals("REFUSED " + refusedInText("INSERT INTO other SELECT v FRO...", "stream", "S"),
            say("EXECUTE IMMEDIATE $$INSERT INTO other SELECT v FROM s; SELECT 1$$"));
        say("COMMIT");
        // The stream's row was consumed once.
        assertEquals("20", say("SELECT v FROM other"));
        assertEquals("0", say("SELECT COUNT(*) FROM s"));
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void aFileTheTransactionLoadedIsNotLoadedAgain(final boolean overHttp, final boolean parallelWrites)
            throws SQLException, IOException {
        open(overHttp, parallelWrites);
        dir = Files.createTempDirectory("text_meets_locks_");
        final Path file = dir.resolve("rows.csv");
        Files.writeString(file, "7,7\n8,8\n");
        say("CREATE STAGE st");
        say("PUT file://" + file.toAbsolutePath() + " @st AUTO_COMPRESS=FALSE");
        say("CREATE TABLE loaded (id INT, v INT)");
        say("BEGIN");
        say("COPY INTO loaded FROM @st");
        assertEquals("REFUSED " + refusedInText("COPY INTO loaded FROM @st", "table", "LOADED"),
            say("EXECUTE IMMEDIATE $$COPY INTO loaded FROM @st; SELECT 1$$"));
        say("COMMIT");
        assertEquals("2", say("SELECT COUNT(*) FROM loaded"));
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void whatTheTransactionDoesNotHoldIsTheTextsToWrite(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        say("BEGIN");
        say("INSERT INTO other VALUES (1)");
        assertEquals("ran", say("""
            BEGIN
              EXECUTE IMMEDIATE $$UPDATE t SET v = v + 10 WHERE id = 1; UPDATE t SET v = v + 10 WHERE id = 1$$;
              RETURN 'ran';
            END"""));
        say("ROLLBACK");
        // The text's statements committed on their own; the transaction's insert went with its rollback.
        assertEquals("20", say("SELECT v FROM t"));
        assertEquals("0", say("SELECT COUNT(*) FROM other"));
    }

    @ParameterizedTest
    @CsvSource(textBlock = MODES)
    public void aTextOfOneStatementBelongsToTheTransaction(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        say("BEGIN");
        say("UPDATE t SET v = v + 1 WHERE id = 1");
        say("EXECUTE IMMEDIATE $$UPDATE t SET v = v + 10 WHERE id = 1$$");
        assertEquals("11", say("SELECT v FROM t"));
        say("ROLLBACK");
        assertEquals("0", say("SELECT v FROM t"));
    }
}
