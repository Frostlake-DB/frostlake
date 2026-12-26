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

package dev.frostlake.persistence;

import dev.frostlake.BlockedThread;
import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;
import dev.frostlake.transaction.TableLockWait;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What a logged statement read of a stage goes to the write-ahead log with it - the rows a COPY loaded and the files it
 * counts as loaded, a scan of staged files, a script: the statement writes no checkpoint, and an engine started on the
 * files as a crash leaves them holds what the first one held, whatever became of the staged files.
 */
public class WalRecordedReadsTest {

    @TempDir
    Path dir;

    private final List<ConcurrentDatabaseEngine> engines = new ArrayList<ConcurrentDatabaseEngine>();
    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private Path staged;
    private int restarts;

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine started : engines) {
            started.shutdown();
        }
    }

    private ConcurrentDatabaseEngine start(final Path data, final boolean parallel) throws IOException {
        // The stages' directory first: an engine takes files beside no log for a former run's.
        Files.createDirectories(data.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallel));
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, data.resolve("wal.log").toString());
        final ConcurrentDatabaseEngine started = new ConcurrentDatabaseEngine(config);
        engines.add(started);
        return started;
    }

    private void prepare(final boolean parallel) throws IOException {
        engine = start(dir.resolve("data"), parallel);
        session = engine.createSession();
        run("CREATE DATABASE d", "USE SCHEMA d.PUBLIC", "CREATE STAGE s",
            "CREATE TABLE t (id INT IDENTITY(1, 1), x INT, w VARCHAR)");
        staged = Files.createDirectories(engine.getEngine().getExecutor()
            .resolveStageFilePath("@D.PUBLIC.S/a.csv").getParent());
    }

    private void run(final String... statements) {
        for (final String statement : statements) {
            engine.executeQuery(statement, session);
        }
    }

    private void stage(final String name, final String text) throws IOException {
        Files.write(staged.resolve(name), text.getBytes(StandardCharsets.UTF_8));
    }

    private static String rows(final ConcurrentDatabaseEngine on, final String sql) {
        final StringBuilder all = new StringBuilder();
        final SessionContext reader = on.createSession();
        on.executeQuery("USE SCHEMA d.PUBLIC", reader);
        for (final Row row : on.executeQuery(sql, reader).getRows()) {
            all.append(all.length() > 0 ? ";" : "");
            for (int i = 0; i < row.getValues().size(); i++) {
                all.append(i > 0 ? "," : "").append(row.getValue(i));
            }
        }
        return all.toString();
    }

    /** An engine started now on the files as they are: the first one's process ended at this moment. */
    private ConcurrentDatabaseEngine crashed(final boolean parallel) throws IOException {
        restarts++;
        final ConcurrentDatabaseEngine restarted =
            start(DirectoryCopies.copy(dir.resolve("data"), dir.resolve("crash" + restarts)), parallel);
        assertEquals("[]", restarted.getEngine().getWalReplayFailures().toString());
        return restarted;
    }

    /** Requires that a query answers the same after a crash as now, and answers the engine started after it. */
    private ConcurrentDatabaseEngine requireSame(final boolean parallel, final String... queries) throws IOException {
        final ConcurrentDatabaseEngine restarted = crashed(parallel);
        for (final String query : queries) {
            assertEquals(rows(engine, query), rows(restarted, query), query);
        }
        return restarted;
    }

    private void requireNoCheckpoint() {
        assertFalse(Files.exists(dir.resolve("data").resolve("wal-checkpoints")), "no checkpoint is written");
    }

    private TreeSet<String> beside() throws IOException {
        final TreeSet<String> names = new TreeSet<String>();
        final Path files = dir.resolve("data").resolve("wal-refreshes");
        if (Files.isDirectory(files)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(files)) {
                for (final Path entry : entries) {
                    final String name = entry.getFileName().toString();
                    names.add(name.substring(name.lastIndexOf('.')));
                }
            }
        }
        return names;
    }

    private static String many(final int from, final int count) {
        final StringBuilder text = new StringBuilder();
        for (int i = from; i < from + count; i++) {
            text.append(i).append(",w").append(i).append("-a-text-that-makes-the-load-too-long-for-a-record\n");
        }
        return text.toString();
    }

    private static final String ALL = "SELECT * FROM t ORDER BY id";
    private static final String HISTORY = "SELECT file_name, status, row_count, row_parsed, first_error_message, last_load_time"
        + " FROM information_schema.load_history ORDER BY 1";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aLoadIsReplayedWithoutItsFiles(final boolean parallel) throws IOException {
        prepare(parallel);
        stage("a.csv", "1,one\n2,two\nbad,three\n");
        run("COPY INTO t (x, w) FROM @s ON_ERROR = CONTINUE");
        requireNoCheckpoint();
        // The file as it was loaded is not loaded again.
        final ConcurrentDatabaseEngine unchanged = crashed(parallel);
        final SessionContext again = unchanged.createSession();
        unchanged.executeQuery("USE SCHEMA d.PUBLIC", again);
        assertEquals("Copy executed with 0 files processed.", String.valueOf(
            unchanged.executeQuery("COPY INTO t (x, w) FROM @s", again).getRows().get(0).getValue(0)));
        stage("a.csv", "7,other\n");
        stage("b.csv", "8,later\n");
        final ConcurrentDatabaseEngine restarted = requireSame(parallel, ALL, HISTORY);
        assertEquals("1,one;2,two", rows(restarted, "SELECT x, w FROM t ORDER BY id"));
        final SessionContext after = restarted.createSession();
        restarted.executeQuery("USE SCHEMA d.PUBLIC", after);
        // Both files are new to the table, and the IDENTITY goes on past what the load drew.
        restarted.executeQuery("COPY INTO t (x, w) FROM @s", after);
        run("COPY INTO t (x, w) FROM @s");
        assertEquals(rows(engine, "SELECT x, w FROM t ORDER BY id"), rows(restarted, "SELECT x, w FROM t ORDER BY id"));
        assertEquals("4,4", rows(restarted, "SELECT COUNT(*), COUNT(DISTINCT id) FROM t"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aLongLoadLiesBesideTheLogOnce(final boolean parallel) throws IOException {
        prepare(parallel);
        stage("a.csv", many(0, 3000));
        run("BEGIN", "COPY INTO t (x, w) FROM @s");
        assertEquals("[.tmp]", beside().toString());
        run("ROLLBACK");
        assertEquals("[]", beside().toString());
        run("BEGIN", "INSERT INTO t (x) VALUES (-1)", "COPY INTO t (x, w) FROM @s", "DELETE FROM t WHERE x = 7", "COMMIT");
        assertEquals("[.rows]", beside().toString());
        requireNoCheckpoint();
        Files.move(staged.resolve("a.csv"), dir.resolve("gone.csv"));
        assertEquals("3000", rows(requireSame(parallel, ALL, HISTORY), "SELECT COUNT(*) FROM t"));
        engine.getEngine().checkpoint();
        assertEquals("[]", beside().toString());
        requireSame(parallel, ALL);
    }

    /** A load whose file beside the log is gone is listed among the replay's failures, never loaded from the stage. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aMissingFileBesideTheLogIsAFailure(final boolean parallel) throws IOException {
        prepare(parallel);
        stage("a.csv", many(0, 3000));
        run("COPY INTO t (x, w) FROM @s");
        final Path copy = DirectoryCopies.copy(dir.resolve("data"), dir.resolve("lost"));
        Files.move(copy.resolve("wal-refreshes"), copy.resolve("elsewhere"));
        final ConcurrentDatabaseEngine restarted = start(copy, parallel);
        assertEquals(1, restarted.getEngine().getWalReplayFailures().size());
        assertEquals("0", rows(restarted, "SELECT COUNT(*) FROM t"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aPurgedFileIsNotKept(final boolean parallel) throws IOException {
        prepare(parallel);
        stage("a.csv", "1,one\n");
        run("COPY INTO t (x, w) FROM @s PURGE = TRUE");
        assertFalse(Files.exists(staged.resolve("a.csv")));
        assertFalse(Files.exists(dir.resolve("data").resolve("wal-purged")));
        requireNoCheckpoint();
        stage("a.csv", "2,staged again\n");
        assertEquals("1,one", rows(requireSame(parallel, ALL, HISTORY), "SELECT x, w FROM t"));
        assertEquals("2,staged again\n", new String(Files.readAllBytes(staged.resolve("a.csv")), StandardCharsets.UTF_8));
    }

    /** What a COPY found nothing of is not loaded by its replay once it is there. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aFileStagedLaterIsNotLoadedByTheReplay(final boolean parallel) throws IOException {
        prepare(parallel);
        run("CREATE TABLE u (x INT, w VARCHAR)", "COPY INTO u FROM @s", "COPY INTO u FROM @%u",
            "COPY INTO u FROM @s FILES = ('a.csv') ON_ERROR = CONTINUE");
        stage("a.csv", "1,one\n");
        requireNoCheckpoint();
        assertEquals("0", rows(requireSame(parallel, HISTORY), "SELECT COUNT(*) FROM u"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTransformationIsNotComputedAgain(final boolean parallel) throws IOException {
        prepare(parallel);
        run("CREATE SEQUENCE q", "CREATE TABLE n (k INT, r VARCHAR)");
        stage("a.csv", "1,one\n2,two\n");
        run("COPY INTO n FROM (SELECT q.NEXTVAL, CURRENT_TIMESTAMP() || $1 FROM @s)");
        requireNoCheckpoint();
        stage("a.csv", "");
        final ConcurrentDatabaseEngine restarted = requireSame(parallel, "SELECT * FROM n ORDER BY k");
        final int next = Integer.parseInt(rows(restarted, "SELECT q.NEXTVAL"));
        assertEquals(true, next > 2, "drew " + next);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aPipesRefreshIsReplayedWithoutItsFiles(final boolean parallel) throws IOException {
        prepare(parallel);
        run("CREATE PIPE p AS COPY INTO t (x, w) FROM @s");
        stage("a.csv", "1,one\n");
        run("ALTER PIPE p REFRESH");
        stage("b.csv", many(10, 2000));
        run("BEGIN", "INSERT INTO t (x) VALUES (5)", "ALTER PIPE p REFRESH", "COMMIT");
        stage("c.csv", "3,three\n");
        run("EXECUTE IMMEDIATE $$ BEGIN INSERT INTO t (x) VALUES (6); ALTER PIPE p REFRESH; END; $$");
        requireNoCheckpoint();
        stage("a.csv", "");
        stage("b.csv", "");
        stage("c.csv", "");
        assertEquals("2004", rows(requireSame(parallel, ALL, HISTORY), "SELECT COUNT(*) FROM t"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aBlocksLoadsAreReplayedInTheirOrder(final boolean parallel) throws IOException {
        prepare(parallel);
        run("CREATE TABLE u (x INT, w VARCHAR)", "CREATE TABLE seen (n INT)");
        stage("a.csv", "1,one\n");
        stage("b.csv", many(0, 2000));
        run("""
            EXECUTE IMMEDIATE $$
            DECLARE loaded INT;
            BEGIN
              COPY INTO t (x, w) FROM @s FILES = ('a.csv');
              SELECT "rows_loaded" INTO :loaded FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()));
              INSERT INTO seen VALUES (:loaded);
              COPY INTO u FROM @s FILES = ('b.csv');
              SELECT "rows_loaded" INTO :loaded FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()));
              INSERT INTO seen VALUES (:loaded);
              COPY INTO u FROM @s FILES = ('a.csv');
            END;
            $$""");
        requireNoCheckpoint();
        stage("a.csv", "");
        stage("b.csv", "");
        assertEquals("1;2000", rows(requireSame(parallel, ALL, HISTORY, "SELECT * FROM u ORDER BY x, w",
            "SELECT * FROM seen ORDER BY n"), "SELECT * FROM seen ORDER BY n"));
    }

    /** A block that goes on after a COPY that failed owes a checkpoint, which keeps what it did. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aFailedLoadInABlockStillOwesACheckpoint(final boolean parallel) throws IOException {
        prepare(parallel);
        stage("bad.csv", "x,y\n");
        stage("good.csv", "1,one\n");
        run("""
            EXECUTE IMMEDIATE $$
            BEGIN
              BEGIN
                COPY INTO t (x, w) FROM @s FILES = ('bad.csv');
              EXCEPTION WHEN OTHER THEN
                INSERT INTO t (x, w) VALUES (0, 'refused');
              END;
              COPY INTO t (x, w) FROM @s FILES = ('good.csv');
            END;
            $$""");
        stage("bad.csv", "5,five\n");
        stage("good.csv", "");
        assertEquals("0,refused;1,one", rows(requireSame(parallel, ALL, HISTORY), "SELECT x, w FROM t ORDER BY x"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScanOfAStageIsReplayedAsItRead(final boolean parallel) throws IOException {
        prepare(parallel);
        stage("a.csv", "1,one\n2,two\n");
        stage("j.json", "{\"b\": 1.50, \"a\": [1, null]}");
        run("CREATE FILE FORMAT js TYPE = JSON",
            "INSERT INTO t (x, w) SELECT $1, $2 || METADATA$FILENAME FROM @s/a.csv",
            "CREATE TABLE c AS SELECT a.$1 AS k, b.$2 AS v FROM @s/a.csv a JOIN @s/a.csv b ON a.$1 = b.$1",
            "CREATE TABLE j AS SELECT $1 AS v FROM @s/j.json (FILE_FORMAT => 'js')",
            "MERGE INTO t USING (SELECT $1 AS k, $2 AS v FROM @s/a.csv) m ON t.x = m.k + 1"
                + " WHEN MATCHED THEN UPDATE SET w = m.v WHEN NOT MATCHED THEN INSERT (x, w) VALUES (m.k * 10, m.v)");
        stage("b.csv", many(0, 2000));
        run("INSERT INTO t (x, w) SELECT $1, $2 FROM @s/b.csv");
        requireNoCheckpoint();
        assertEquals("[.rows]", beside().toString());
        stage("a.csv", "9,nine\n");
        stage("b.csv", "");
        stage("j.json", "{}");
        requireSame(parallel, ALL, "SELECT * FROM c ORDER BY k", "SELECT v, TYPEOF(v:b) FROM j");
    }

    /** Two scans of a file a block changed between them each replay as they read. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aFileChangedBetweenTwoScansIsReadTwice(final boolean parallel) throws IOException {
        prepare(parallel);
        run("CREATE TABLE u (w VARCHAR)", """
            EXECUTE IMMEDIATE $$
            BEGIN
              COPY INTO @s/out.csv FROM (SELECT 'first') SINGLE = TRUE OVERWRITE = TRUE
                FILE_FORMAT = (TYPE = CSV COMPRESSION = NONE);
              INSERT INTO u SELECT $1 FROM @s/out.csv;
              COPY INTO @s/out.csv FROM (SELECT 'the second') SINGLE = TRUE OVERWRITE = TRUE
                FILE_FORMAT = (TYPE = CSV COMPRESSION = NONE);
              INSERT INTO u SELECT $1 FROM @s/out.csv;
            END;
            $$""");
        requireNoCheckpoint();
        assertEquals("first;the second", rows(requireSame(parallel, "SELECT w FROM u ORDER BY w"),
            "SELECT w FROM u ORDER BY w"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScriptRunsAgainAsItWasRead(final boolean parallel) throws IOException {
        prepare(parallel);
        stage("a.csv", "1,one\n");
        stage("run.sql", "INSERT INTO t (x, w) VALUES (4, 'by the script'); COPY INTO t (x, w) FROM @s/a.csv;");
        run("EXECUTE IMMEDIATE FROM @s/run.sql");
        requireNoCheckpoint();
        stage("run.sql", "DROP TABLE t;");
        stage("a.csv", "");
        assertEquals("1,one;4,by the script",
            rows(requireSame(parallel, ALL, HISTORY), "SELECT x, w FROM t ORDER BY x"));
    }

    /** Nothing is left beside the log of a statement that is not logged. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void whatIsNotLoggedLeavesNoFile(final boolean parallel) throws IOException {
        prepare(parallel);
        stage("b.csv", many(0, 2000));
        run("SELECT COUNT(*) FROM @s/b.csv");
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                run("INSERT INTO t (x) SELECT $2 FROM @s/b.csv");
            }
        });
        run("BEGIN", "INSERT INTO t (x, w) SELECT $1, $2 FROM @s/b.csv", "ROLLBACK");
        assertEquals("[]", beside().toString());
    }

    /** The statement waits for another transaction's rows and is computed again: what counts is what it read last. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScanComputedAgainAfterALockWaitIsReplayedAsItStood(final boolean parallel) throws Exception {
        prepare(parallel);
        run("INSERT INTO t (x, w) VALUES (1, 'a'), (2, 'b')");
        stage("a.csv", "1,first\n3,third\n");
        final SessionContext other = engine.createSession();
        engine.executeQuery("USE SCHEMA d.PUBLIC", other);
        engine.executeQuery("BEGIN", other);
        engine.executeQuery("UPDATE t SET x = 3 WHERE x = 2", other);
        final List<RuntimeException> failures = new ArrayList<RuntimeException>();
        final Thread waiting = new Thread("scan") {
            @Override
            public void run() {
                try {
                    engine.executeQuery("UPDATE t SET w = q.w FROM (SELECT $1::INT AS x, $2 AS w FROM @s) q"
                        + " WHERE t.x = q.x", session);
                } catch (final RuntimeException failed) {
                    failures.add(failed);
                }
            }
        };
        waiting.start();
        BlockedThread.await(waiting, TableLockWait.class, "await", null);
        stage("a.csv", "1,second\n3,fourth\n");
        engine.executeQuery("COMMIT", other);
        BoundedWait.join(waiting);
        assertEquals("[]", failures.toString());
        assertEquals("1,second;3,fourth", rows(engine, "SELECT x, w FROM t ORDER BY id"));
        stage("a.csv", "1,changed\n");
        requireSame(parallel, ALL);
    }
}
