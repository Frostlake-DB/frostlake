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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a hybrid table's foreign keys ask of one statement (documented): the keys hold among hybrid tables of one
 * database and name no table that is not hybrid, every row a statement writes names a parent row, the rows of a
 * table that is its own parent are judged as the statement leaves them, and a refused statement writes nothing. Each
 * case runs where sessions take turns, where they write in parallel, both with the write-ahead log, which the rows
 * are read back from, and where DML applies at once.
 */
public class HybridForeignKeyStatementRulesTest {

    private static final String OTHER_DATABASE =
        "FOREIGN KEY constraints are supported only among hybrid tables that belong to the same database.";
    private static final String C_KEY = "Foreign key constraint \"SYS_INDEX_C_FOREIGN_KEY_PID_P_ID\" was violated.";
    private static final String TREE_KEY =
        "Foreign key constraint \"SYS_INDEX_TREE_FOREIGN_KEY_PARENT_TREE_ID\" was violated.";

    @TempDir
    Path dir;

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
        if (deferredApply) {
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        }
        engine = new ConcurrentDatabaseEngine(config);
        engines.add(engine);
        session = engine.createSession();
    }

    private void prepare(final boolean parallelWrites, final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("CREATE DATABASE d", "USE SCHEMA d.PUBLIC", "CREATE HYBRID TABLE p (id INT PRIMARY KEY, v VARCHAR)",
            "CREATE HYBRID TABLE c (id INT PRIMARY KEY, pid INT, FOREIGN KEY (pid) REFERENCES p (id))",
            "INSERT INTO p VALUES (1, 'a'), (2, 'b'), (3, 'c')");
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
    public void aKeyNamesNoTableOfAnotherDatabase(final boolean parallelWrites, final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        run("CREATE DATABASE far", "CREATE HYBRID TABLE far.PUBLIC.fp (id INT PRIMARY KEY)", "USE SCHEMA d.PUBLIC",
            "CREATE SCHEMA d.s2", "CREATE HYBRID TABLE d.s2.np (id INT PRIMARY KEY)", "USE SCHEMA d.PUBLIC");
        assertEquals(OTHER_DATABASE, refusal("CREATE HYBRID TABLE x1 (id INT PRIMARY KEY, pid INT,"
            + " FOREIGN KEY (pid) REFERENCES far.PUBLIC.fp (id))"));
        assertEquals(OTHER_DATABASE,
            refusal("CREATE HYBRID TABLE x1 (id INT PRIMARY KEY, pid INT REFERENCES far.PUBLIC.fp (id))"));
        assertEquals(OTHER_DATABASE,
            refusal("CREATE OR REPLACE HYBRID TABLE c (id INT PRIMARY KEY, pid INT REFERENCES far.PUBLIC.fp)"));
        run("CREATE HYBRID TABLE x2 (id INT PRIMARY KEY, pid INT)");
        assertEquals(OTHER_DATABASE,
            refusal("ALTER TABLE x2 ADD CONSTRAINT x2_fk FOREIGN KEY (pid) REFERENCES far.PUBLIC.fp (id)"));
        // A table of another schema of the database is a parent, and a table that is no hybrid table holds no row
        // to its key.
        run("CREATE HYBRID TABLE x3 (id INT PRIMARY KEY, pid INT REFERENCES d.s2.np (id))",
            "CREATE TABLE x4 (id INT PRIMARY KEY, pid INT REFERENCES far.PUBLIC.fp (id))",
            "INSERT INTO d.s2.np VALUES (7)", "INSERT INTO x3 VALUES (1, 7)", "INSERT INTO x4 VALUES (1, 99)");
        assertEquals("Foreign key constraint \"SYS_INDEX_X3_FOREIGN_KEY_PID_NP_ID\" was violated.",
            refusal("INSERT INTO x3 VALUES (2, 8)"));
        requireRows(parallelWrites, deferredApply, "SELECT LISTAGG(table_name, ' ') WITHIN GROUP (ORDER BY table_name)"
            + " FROM d.information_schema.tables WHERE table_schema = 'PUBLIC'", "C P X2 X3 X4");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aKeyNamesNoTableThatIsNotHybrid(final boolean parallelWrites, final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        run("CREATE TABLE std (id INT PRIMARY KEY)", "CREATE HYBRID TABLE y2 (id INT PRIMARY KEY, pid INT)");
        assertEquals(OTHER_DATABASE, refusal("CREATE HYBRID TABLE y1 (id INT PRIMARY KEY, pid INT,"
            + " FOREIGN KEY (pid) REFERENCES std (id))"));
        assertEquals(OTHER_DATABASE,
            refusal("CREATE HYBRID TABLE y1 (id INT PRIMARY KEY, pid INT REFERENCES std (id))"));
        assertEquals(OTHER_DATABASE,
            refusal("CREATE OR REPLACE HYBRID TABLE y2 (id INT PRIMARY KEY, pid INT REFERENCES d.PUBLIC.std)"));
        assertEquals(OTHER_DATABASE,
            refusal("ALTER TABLE y2 ADD CONSTRAINT y2_fk FOREIGN KEY (pid) REFERENCES std (id)"));
        // A table that is not hybrid names a hybrid one, holding no row to the key, and a hybrid table names itself
        // while a table that is not hybrid has its name.
        run("CREATE TABLE y3 (id INT, pid INT REFERENCES p (id))", "INSERT INTO y3 VALUES (1, 99)",
            "CREATE TABLE y4 (id INT PRIMARY KEY, up INT)",
            "CREATE OR REPLACE HYBRID TABLE y4 (id INT PRIMARY KEY, up INT, FOREIGN KEY (up) REFERENCES y4 (id))",
            "INSERT INTO y4 VALUES (1, 1)");
        requireRows(parallelWrites, deferredApply, "SELECT LISTAGG(table_name, ' ') WITHIN GROUP (ORDER BY table_name)"
            + " FROM d.information_schema.tables WHERE table_schema = 'PUBLIC'", "C P STD Y2 Y3 Y4");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void everyRowOfAStatementNamesAParentRow(final boolean parallelWrites, final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        run("INSERT INTO c VALUES (11, 1), (12, 2), (13, 2)");
        assertEquals(C_KEY, refusal("INSERT INTO c VALUES (14, 3), (15, 4), (16, 1)"));
        assertEquals(C_KEY, refusal("INSERT INTO c VALUES (14, NULL)"));
        assertEquals(C_KEY, refusal("INSERT INTO c SELECT id + 20, id + 1 FROM p"));
        run("INSERT INTO c SELECT id + 20, id FROM p");
        // A parent row the transaction wrote counts, and one it deleted does not.
        run("BEGIN", "INSERT INTO p VALUES (4, 'd')", "INSERT INTO c VALUES (15, 4), (16, 4.0)",
            "DELETE FROM c WHERE pid = 3", "DELETE FROM p WHERE id = 3");
        assertEquals(C_KEY, refusal("INSERT INTO c VALUES (17, 4), (18, 3)"));
        run("COMMIT");
        // The rows an INSERT OVERWRITE writes name parent rows too, and a refused one leaves the table as it was.
        assertEquals(C_KEY, refusal("INSERT OVERWRITE INTO c VALUES (31, 1), (32, 9)"));
        requireRows(parallelWrites, deferredApply, "SELECT LISTAGG(id || '>' || pid, ' ') WITHIN GROUP (ORDER BY id)"
            + " FROM c", "11>1 12>2 13>2 15>4 16>4 21>1 22>2");
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void theRowsOfATableThatIsItsOwnParentAreJudgedAsTheStatementLeavesThem(final boolean parallelWrites,
                                                                                  final boolean deferredApply) {
        prepare(parallelWrites, deferredApply);
        run("CREATE HYBRID TABLE tree (id INT PRIMARY KEY, parent INT, FOREIGN KEY (parent) REFERENCES tree (id))",
            "INSERT INTO tree VALUES (1, 1)", "INSERT INTO tree VALUES (2, 1), (3, 2)");
        // Renumbered together, the rows go on naming each other.
        assertEquals("3,0", run("UPDATE tree SET id = id + 10, parent = parent + 10"));
        assertEquals("11>11 12>11 13>12",
            run("SELECT LISTAGG(id || '>' || parent, ' ') WITHIN GROUP (ORDER BY id) FROM tree"));
        assertEquals("2,0", run("UPDATE tree SET id = id + 10, parent = IFF(parent > 11, parent + 10, parent)"
            + " WHERE id > 11"));
        // A parent that is not among them, a key a row left behind still names, and a row taken from under its child.
        assertEquals(TREE_KEY, refusal("UPDATE tree SET parent = 99 WHERE id = 23"));
        assertEquals(TREE_KEY, refusal("UPDATE tree SET parent = parent + 100 WHERE id > 11"));
        assertEquals(TREE_KEY, refusal("UPDATE tree SET id = 50 WHERE id = 11"));
        assertEquals(TREE_KEY, refusal("UPDATE tree SET id = 50, parent = 50 WHERE id = 11"));
        assertEquals(TREE_KEY, refusal("UPDATE tree SET parent = NULL WHERE id = 23"));
        assertEquals(TREE_KEY, refusal("DELETE FROM tree WHERE id = 22"));
        // A row of one statement is the parent of the next, and no later one's.
        assertEquals(TREE_KEY, refusal("INSERT INTO tree VALUES (31, 32), (32, 11)"));
        run("INSERT INTO tree VALUES (32, 11), (31, 32)", "DELETE FROM tree WHERE id IN (31, 32)");
        requireRows(parallelWrites, deferredApply,
            "SELECT LISTAGG(id || '>' || parent, ' ') WITHIN GROUP (ORDER BY id) FROM d.PUBLIC.tree",
            "11>11 22>11 23>22");
    }
}
