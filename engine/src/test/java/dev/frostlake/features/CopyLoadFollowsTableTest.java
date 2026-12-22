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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What COPY has loaded belongs to the table and not to its name: a rename, a move, a SWAP WITH and an UNDROP keep it
 * with the table's rows, whether the load had committed or was still open in another session's transaction, and a table
 * that takes the name has loaded nothing.
 */
public class CopyLoadFollowsTableTest {

    private static final String NOTHING = "Copy executed with 0 files processed.";
    private static final String HISTORY = "SELECT SCHEMA_NAME || '.' || TABLE_NAME || ' ' || FILE_NAME || ' ' || ROW_COUNT"
        + " FROM INFORMATION_SCHEMA.LOAD_HISTORY ORDER BY 1";

    @TempDir
    Path dir;

    private ConcurrentDatabaseEngine engine;
    private SessionContext a;
    private SessionContext b;
    private Path file;

    @BeforeEach
    public void setUp() throws IOException {
        engine = new ConcurrentDatabaseEngine();
        a = engine.createSession();
        b = engine.createSession();
        file = dir.resolve("ok.csv");
        Files.writeString(file, "1,a\n2,b\n");
        run(a, "CREATE DATABASE d");
        run(a, "CREATE STAGE d.public.st");
        run(a, "PUT file://" + file + " @d.public.st AUTO_COMPRESS=FALSE");
        run(a, "CREATE SCHEMA d.other");
        for (final SessionContext session : new SessionContext[] {a, b}) {
            run(session, "USE SCHEMA d.public");
        }
        run(a, "CREATE TABLE t (id INT, v STRING)");
        run(a, "CREATE TABLE u (id INT, v STRING)");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    /** A statement's answer: the first cell of each row. */
    private String run(final SessionContext session, final String sql) {
        final ExecutionResult result = engine.execute(sql, session);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
        final List<ResultSet> sets = result.getResultSets();
        final ResultSet rs = sets.get(sets.size() - 1);
        final StringBuilder out = new StringBuilder();
        while (rs.next()) {
            out.append(out.length() > 0 ? " ;; " : "").append(rs.getValue(0));
        }
        return out.toString();
    }

    /** A COPY of the shared file, which answers whether the table still needed it, and the rows the table then has. */
    private String copyAndCount(final String table) {
        final String copied = run(a, "COPY INTO " + table + " FROM @st");
        return (NOTHING.equals(copied) ? "skipped " : "loaded ") + run(a, "SELECT COUNT(*) FROM " + table);
    }

    /** A load another session renames, moves or swaps the table under, committed after that. */
    private void openLoadThen(final String... ddl) {
        run(a, "BEGIN");
        run(a, "COPY INTO t FROM @st");
        for (final String statement : ddl) {
            run(b, statement);
        }
        run(a, "COMMIT");
    }

    @Test
    public void aRenameDuringAnOpenLoadKeepsIt() {
        openLoadThen("ALTER TABLE t RENAME TO t2");
        assertEquals("PUBLIC.T2 st/ok.csv 2", run(a, HISTORY));
        assertEquals("skipped 2", copyAndCount("t2"));
        run(a, "CREATE TABLE t (id INT, v STRING)");
        assertEquals("loaded 2", copyAndCount("t"));
    }

    @Test
    public void theLoadingTransactionItselfSkipsTheFileOfTheRenamedTable() {
        run(a, "BEGIN");
        run(a, "COPY INTO t FROM @st");
        run(b, "ALTER TABLE t RENAME TO t2");
        assertEquals("skipped 2", copyAndCount("t2"));
        run(a, "ROLLBACK");
        assertEquals("", run(a, HISTORY));
        assertEquals("loaded 2", copyAndCount("t2"));
    }

    @Test
    public void aMoveDuringAnOpenLoadKeepsIt() {
        openLoadThen("ALTER TABLE t RENAME TO d.other.t2");
        assertEquals("OTHER.T2 st/ok.csv 2", run(a, HISTORY));
        assertEquals("skipped 2", copyAndCount("d.other.t2"));
    }

    @Test
    public void aRenamedSchemaAndDatabaseKeepTheirTablesLoads() {
        run(a, "CREATE TABLE d.other.w (id INT, v STRING)");
        run(a, "PUT file://" + file + " @d.other.%w AUTO_COMPRESS=FALSE");
        run(a, "BEGIN");
        run(a, "COPY INTO d.other.w");
        run(b, "ALTER SCHEMA d.other RENAME TO d.moved");
        run(a, "COMMIT");
        assertEquals(NOTHING, run(a, "COPY INTO d.moved.w"));
        run(b, "ALTER DATABASE d RENAME TO e");
        assertEquals("MOVED.W", run(a, "SELECT SCHEMA_NAME || '.' || TABLE_NAME FROM"
            + " e.INFORMATION_SCHEMA.LOAD_HISTORY"));
        assertEquals(NOTHING, run(a, "COPY INTO e.moved.w"));
        assertEquals("2", run(a, "SELECT COUNT(*) FROM e.moved.w"));
    }

    @Test
    public void swappedTablesTradeTheirLoads() {
        assertEquals("loaded 2", copyAndCount("t"));
        run(a, "ALTER TABLE t SWAP WITH u");
        assertEquals("PUBLIC.U st/ok.csv 2", run(a, HISTORY));
        assertEquals("skipped 2", copyAndCount("u"));
        assertEquals("loaded 2", copyAndCount("t"));
    }

    @Test
    public void aSwapDuringAnOpenLoadTradesItToo() {
        openLoadThen("ALTER TABLE t SWAP WITH u");
        assertEquals("PUBLIC.U st/ok.csv 2", run(a, HISTORY));
        assertEquals("skipped 2", copyAndCount("u"));
        assertEquals("loaded 2", copyAndCount("t"));
    }

    @Test
    public void theFilesOfItsOwnStageStayLoadedThroughASwapAndAnUndrop() {
        run(a, "PUT file://" + file + " @%t AUTO_COMPRESS=FALSE");
        run(a, "COPY INTO t");
        run(a, "ALTER TABLE t SWAP WITH u");
        assertEquals(NOTHING, run(a, "COPY INTO u"));
        run(a, "DROP TABLE u");
        run(a, "UNDROP TABLE u");
        assertEquals(NOTHING, run(a, "COPY INTO u"));
        assertEquals("2", run(a, "SELECT COUNT(*) FROM u"));
        // The files are the other table's no more: t has a stage of its own, which is empty.
        run(a, "PUT file://" + file + " @%t AUTO_COMPRESS=FALSE");
        assertEquals("ok.csv", run(a, "COPY INTO t"));
    }

    @Test
    public void anUndroppedTableSchemaAndDatabaseStillSkipWhatTheyLoaded() {
        assertEquals("loaded 2", copyAndCount("t"));
        run(a, "DROP TABLE t");
        assertEquals("", run(a, HISTORY));
        run(a, "UNDROP TABLE t");
        assertEquals("skipped 2", copyAndCount("t"));
        run(a, "DROP SCHEMA d.public");
        run(a, "UNDROP SCHEMA d.public");
        run(a, "USE SCHEMA d.public");
        assertEquals("skipped 2", copyAndCount("t"));
        run(a, "DROP DATABASE d");
        run(a, "UNDROP DATABASE d");
        run(a, "USE SCHEMA d.public");
        assertEquals("skipped 2", copyAndCount("t"));
    }

    @Test
    public void aLoadCommittedIntoADroppedTableComesBackWithIt() {
        openLoadThen("DROP TABLE t");
        assertEquals("", run(a, HISTORY));
        run(a, "UNDROP TABLE t");
        assertEquals("skipped 2", copyAndCount("t"));
    }

    @Test
    public void aTableReplacedDuringAnOpenLoadHasLoadedNothing() {
        openLoadThen("CREATE OR REPLACE TABLE t (id INT, v STRING)");
        assertEquals("", run(a, HISTORY));
        assertEquals("0", run(a, "SELECT COUNT(*) FROM t"));
        assertEquals("loaded 2", copyAndCount("t"));
        assertEquals("PUBLIC.T st/ok.csv 2", run(a, HISTORY));
    }

    @Test
    public void aTruncateForgetsTheLoadsOfTheTableRenamedBeforeItsCommit() {
        assertEquals("loaded 2", copyAndCount("t"));
        run(a, "BEGIN");
        run(a, "TRUNCATE TABLE t");
        run(b, "ALTER TABLE t RENAME TO t2");
        run(b, "CREATE TABLE t (id INT, v STRING)");
        run(b, "COPY INTO t FROM @st");
        run(a, "COMMIT");
        assertEquals("PUBLIC.T st/ok.csv 2", run(a, HISTORY));
        assertEquals("loaded 2", copyAndCount("t2"));
        assertEquals("skipped 2", copyAndCount("t"));
    }

    @Test
    public void aCloneHasLoadedNothing() {
        assertEquals("loaded 2", copyAndCount("t"));
        run(a, "CREATE TABLE c CLONE t");
        assertEquals("PUBLIC.T st/ok.csv 2", run(a, HISTORY));
        assertEquals("loaded 4", copyAndCount("c"));
    }

    @Test
    public void twoSessionsTemporaryTablesOfOneNameLoadApart() {
        for (final SessionContext session : new SessionContext[] {a, b}) {
            run(session, "CREATE TEMPORARY TABLE tmp (id INT, v STRING)");
            assertEquals("st/ok.csv", run(session, "COPY INTO tmp FROM @st"));
            assertEquals(NOTHING, run(session, "COPY INTO tmp FROM @st"));
            assertEquals("2", run(session, "SELECT COUNT(*) FROM tmp"));
        }
    }

    @Test
    public void copyHistoryIsReadUnderTheTablesPresentName() {
        assertEquals("loaded 2", copyAndCount("t"));
        run(a, "ALTER TABLE t RENAME TO t2");
        assertEquals("D.PUBLIC.T2 2", run(a, "SELECT TABLE_CATALOG_NAME || '.' || TABLE_SCHEMA_NAME || '.' || TABLE_NAME"
            + " || ' ' || ROW_COUNT FROM TABLE(INFORMATION_SCHEMA.COPY_HISTORY(TABLE_NAME => 'T2',"
            + " START_TIME => DATEADD(HOUR, -1, CURRENT_TIMESTAMP())))"));
    }
}
