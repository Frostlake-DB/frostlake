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
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table that a TRUNCATE or an INSERT OVERWRITE emptied and that got its rows back - the statement failed, or its
 * transaction rolled back - keeps what it knew beside the rows: the files it has loaded, so a COPY does not load them
 * a second time, and the place its AUTOINCREMENT column counts from, so no number is handed out twice. Once the
 * emptying is committed the files load again; the counter goes on from where it was either way. The same whichever
 * way the engine applies DML: buffered until the COMMIT, with sessions taking turns or writing in parallel - both on
 * the write-ahead log, which the rows are read back from - or applied at once.
 */
public class EmptiedTableUndoKeepsItsHistoryTest {

    private static final String NULL_X =
        "DML operation to table L failed on column X with error: NULL result in a non-nullable column";
    private static final String NULL_I =
        "DML operation to table I failed on column X with error: NULL result in a non-nullable column";
    private static final String NONE_LOADED = "Copy executed with 0 files processed.";
    private static final String LOADED = "st/rows.csv,LOADED,2,2,1,0,null,null,null,null";

    @TempDir
    Path dir;

    @TempDir
    Path files;

    private final List<ConcurrentDatabaseEngine> engines = new ArrayList<ConcurrentDatabaseEngine>();
    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine started : engines) {
            started.shutdown();
        }
    }

    /** Starts an engine: on the write-ahead log where DML is buffered until the COMMIT, without it otherwise. */
    private void start(final boolean parallelWrites, final boolean deferredApply) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        config.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, String.valueOf(deferredApply));
        config.setProperty(EngineConfig.PROP_STAGE_FILE_URL_ENABLED, "true");
        if (deferredApply) {
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        }
        engine = new ConcurrentDatabaseEngine(config);
        engines.add(engine);
        session = engine.createSession();
    }

    /** The table src, whose second row holds a NULL that neither l nor i takes. */
    private void prepare(final boolean parallelWrites, final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("CREATE DATABASE d", "USE SCHEMA d.PUBLIC", "CREATE TABLE src (k INT, a INT)",
            "INSERT INTO src VALUES (1, 2), (2, NULL)");
    }

    private String run(final String... statements) {
        String last = null;
        for (final String statement : statements) {
            final StringBuilder text = new StringBuilder();
            for (final Row row : engine.executeQuery(statement, session).getRows()) {
                text.append(text.length() > 0 ? " | " : "");
                for (int i = 0; i < row.getValues().size(); i++) {
                    text.append(i > 0 ? "," : "").append(row.getValue(i));
                }
            }
            last = text.toString();
        }
        return last;
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql, session);
            }
        }, sql).getMessage();
    }

    /** The session reads the rows, and where the log holds them an engine recovering from it does. */
    private void requireRows(final boolean parallelWrites, final boolean deferredApply, final String query,
                             final String expected) {
        assertEquals(expected, run(query));
        if (deferredApply) {
            // The process ends here.
            start(parallelWrites, true);
            assertTrue(engine.getEngine().getWalReplayFailures().isEmpty(),
                String.valueOf(engine.getEngine().getWalReplayFailures()));
            assertEquals(expected, run("USE SCHEMA d.PUBLIC", query));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void theFilesLoadedStayLoadedUntilTheEmptyingIsCommitted(final boolean parallelWrites,
                                                                   final boolean deferredApply) throws IOException {
        prepare(parallelWrites, deferredApply);
        final Path file = files.resolve("rows.csv");
        Files.write(file, "7\n8\n".getBytes(StandardCharsets.UTF_8));
        run("CREATE TABLE l (x INT NOT NULL)", "CREATE STAGE st", "PUT 'file://" + file + "' @st AUTO_COMPRESS = FALSE");
        assertEquals(LOADED, run("COPY INTO l FROM @st"));
        // The table is emptied before the row that cannot be written is met.
        assertEquals(NULL_X, refusal("INSERT OVERWRITE INTO l SELECT a FROM src ORDER BY k"));
        assertEquals(NONE_LOADED, run("COPY INTO l FROM @st"));
        run("BEGIN", "TRUNCATE TABLE l", "ROLLBACK");
        assertEquals(NONE_LOADED, run("COPY INTO l FROM @st"));
        run("BEGIN", "INSERT OVERWRITE INTO l VALUES (1)", "ROLLBACK");
        assertEquals(NONE_LOADED, run("COPY INTO l FROM @st"));
        run("BEGIN", "INSERT INTO l VALUES (5)");
        assertEquals(NULL_X, refusal("INSERT OVERWRITE INTO l SELECT a FROM src ORDER BY k"));
        run("COMMIT");
        assertEquals(NONE_LOADED, run("COPY INTO l FROM @st"));
        assertEquals("5 | 7 | 8", run("SELECT x FROM l ORDER BY x"));
        // Committed, either statement forgets the files: alone, or with its transaction.
        run("TRUNCATE TABLE l");
        assertEquals(LOADED, run("COPY INTO l FROM @st"));
        run("BEGIN", "INSERT OVERWRITE INTO l VALUES (1)");
        assertEquals(LOADED, run("COPY INTO l FROM @st"));
        run("COMMIT");
        assertEquals(NONE_LOADED, run("COPY INTO l FROM @st"));
        requireRows(parallelWrites, deferredApply, "SELECT x FROM l ORDER BY x", "1 | 7 | 8");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void theCounterGoesOnFromWhereItWas(final boolean parallelWrites, final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        run("CREATE TABLE i (id INT AUTOINCREMENT, x INT NOT NULL)", "INSERT INTO i (x) VALUES (1), (2)");
        // The numbers a refused statement drew are not handed out again, and none below them is.
        assertEquals(NULL_I, refusal("INSERT OVERWRITE INTO i (x) SELECT a FROM src ORDER BY k"));
        run("INSERT INTO i (x) VALUES (3)");
        assertEquals("1,1 | 2,2 | 5,3", run("SELECT id, x FROM i ORDER BY id"));
        run("BEGIN", "TRUNCATE TABLE i", "ROLLBACK", "INSERT INTO i (x) VALUES (4)");
        assertEquals("1,1 | 2,2 | 5,3 | 6,4", run("SELECT id, x FROM i ORDER BY id"));
        run("BEGIN", "INSERT OVERWRITE INTO i (x) VALUES (9)", "ROLLBACK", "INSERT INTO i (x) VALUES (5)");
        assertEquals("1,1 | 2,2 | 5,3 | 6,4 | 8,5", run("SELECT id, x FROM i ORDER BY id"));
        // A committed TRUNCATE or INSERT OVERWRITE empties the rows and leaves the counter.
        run("TRUNCATE TABLE i", "INSERT INTO i (x) VALUES (6)");
        assertEquals("9,6", run("SELECT id, x FROM i ORDER BY id"));
        run("INSERT OVERWRITE INTO i (x) VALUES (7)");
        requireRows(parallelWrites, deferredApply, "SELECT id, x FROM i ORDER BY id", "10,7");
    }
}
