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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.Table;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A commit that fails once its rows are written, and is taken back, changed nothing: the table's last data change,
 * the count of its writes and its change token are what they were, and LAST_ALTERED is not moved to the failed
 * commit. A statement whose own commit fails did not run against the table, so LAST_ALTERED is what it was before
 * the statement; the DML statements of a transaction did run, and LAST_ALTERED stays where they moved it when the
 * COMMIT fails. In both lock modes, and across a restart from the write-ahead log.
 *
 * <p>The commit is failed through the transaction's own end-of-transaction work, so the class is embedded-only.
 */
public class ChangeStampAfterFailedCommitTest {

    private static final String LAST_ALTERED =
        "SELECT LAST_ALTERED FROM d.INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'X'";

    /** The engine whose running statement's transaction {@link #failTheCommitOfTheStatement} fails. */
    private static volatile DatabaseEngine hooked;

    @TempDir
    Path dir;

    private DatabaseEngine engine;

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private static EngineConfig config(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return new EngineConfig(properties);
    }

    private EngineConfig walConfig(final boolean parallelWrites) {
        final EngineConfig cfg = config(parallelWrites);
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return cfg;
    }

    /** Leaves work for the end of the one open transaction that fails once the transaction's rows are written. */
    private static void failTheCommit(final DatabaseEngine engine) {
        Transaction open = null;
        for (final Transaction each : engine.getTransactionManager().getActiveTransactions()) {
            assertNull(open, "one transaction is open");
            open = each;
        }
        open.onOutcome(new TransactionOutcome() {
            @Override
            public void committed() {
                throw new IllegalStateException("the end failed");
            }

            @Override
            public void rolledBack() {
                // Nothing to take back.
            }
        });
    }

    /** Called by a function inside a statement: the statement's own commit fails once its rows are written. */
    public static int failTheCommitOfTheStatement() {
        failTheCommit(hooked);
        return 2;
    }

    private Table table() {
        return engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getTable("X");
    }

    /** The table's last data change, the count of its writes and its change token. */
    private List<Object> dataStamps() {
        final Table x = table();
        return Arrays.<Object>asList(x.getLastDataChange(), Long.valueOf(x.getDataChangeCount()),
            Long.valueOf(x.getChangeToken()));
    }

    /** Returns once the clock reads a later millisecond: LAST_ALTERED is kept to the millisecond. */
    private static void awaitALaterMillisecond() {
        final long read = System.currentTimeMillis();
        while (System.currentTimeMillis() <= read) {
            Thread.onSpinWait();
        }
    }

    private String lastAltered() {
        return String.valueOf(engine.executeQuery(LAST_ALTERED).getRows().get(0).getValue(0));
    }

    private String rows() {
        return String.valueOf(engine.executeQuery("SELECT LISTAGG(i, ',') WITHIN GROUP (ORDER BY i) FROM d.PUBLIC.x")
            .getRows().get(0).getValue(0));
    }

    private void createTableAndFunction() {
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.x (i INT)");
        engine.execute("INSERT INTO d.PUBLIC.x VALUES (1)");
        engine.execute("""
            CREATE FUNCTION d.PUBLIC.fails_at_the_end() RETURNS INT LANGUAGE JAVA HANDLER = 'F.f' AS $$
            class F {
                public static int f() {
                    return dev.frostlake.transaction.ChangeStampAfterFailedCommitTest.failTheCommitOfTheStatement();
                }
            }
            $$""");
    }

    private void failTheStatementAtItsCommit(final String sql) {
        hooked = engine;
        try {
            assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.execute(sql);
                }
            });
        } finally {
            hooked = null;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aFailedCommitLeavesTheStampsWhereItsStatementsLeftThem(final boolean parallelWrites) {
        engine = new DatabaseEngine(config(parallelWrites));
        createTableAndFunction();
        final List<Object> before = dataStamps();
        final String alteredBefore = lastAltered();
        awaitALaterMillisecond();
        engine.execute("BEGIN");
        engine.execute("INSERT INTO d.PUBLIC.x VALUES (2)");
        engine.execute("UPDATE d.PUBLIC.x SET i = 5 WHERE i = 1");
        // The statements ran against the table, which moves LAST_ALTERED; its rows are written by the COMMIT.
        assertEquals(before, dataStamps());
        final String alteredByTheStatements = lastAltered();
        assertNotEquals(alteredBefore, alteredByTheStatements);
        failTheCommit(engine);
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("COMMIT");
            }
        });
        assertEquals("1", rows());
        assertEquals(before, dataStamps(), "the commit that was taken back wrote nothing");
        assertEquals(alteredByTheStatements, lastAltered(), "the failed COMMIT moves nothing");
        // The table's next change moves them as ever.
        awaitALaterMillisecond();
        engine.execute("INSERT INTO d.PUBLIC.x VALUES (3)");
        assertNotEquals(before, dataStamps());
        assertNotEquals(alteredByTheStatements, lastAltered());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementWhoseOwnCommitFailsMovesNothing(final boolean parallelWrites) {
        engine = new DatabaseEngine(config(parallelWrites));
        createTableAndFunction();
        final List<Object> before = dataStamps();
        final String alteredBefore = lastAltered();
        failTheStatementAtItsCommit("INSERT INTO d.PUBLIC.x SELECT d.PUBLIC.fails_at_the_end()");
        assertEquals("1", rows());
        assertEquals(before, dataStamps(), "the commit that was taken back wrote nothing");
        assertEquals(alteredBefore, lastAltered(), "the statement did not run against the table");
        failTheStatementAtItsCommit("UPDATE d.PUBLIC.x SET i = d.PUBLIC.fails_at_the_end()");
        failTheStatementAtItsCommit("DELETE FROM d.PUBLIC.x WHERE i < d.PUBLIC.fails_at_the_end()");
        failTheStatementAtItsCommit("""
            MERGE INTO d.PUBLIC.x USING (SELECT d.PUBLIC.fails_at_the_end() AS i) s ON x.i = s.i
            WHEN NOT MATCHED THEN INSERT VALUES (s.i)""");
        assertEquals("1", rows());
        assertEquals(before, dataStamps());
        assertEquals(alteredBefore, lastAltered());
        // A statement that changes no row and ends moves LAST_ALTERED, and the table's next change the rest.
        awaitALaterMillisecond();
        engine.execute("DELETE FROM d.PUBLIC.x WHERE i = 99");
        final String alteredByTheDelete = lastAltered();
        assertNotEquals(alteredBefore, alteredByTheDelete);
        assertEquals(before, dataStamps());
        awaitALaterMillisecond();
        engine.execute("INSERT INTO d.PUBLIC.x VALUES (3)");
        assertNotEquals(before, dataStamps());
        assertNotEquals(alteredByTheDelete, lastAltered());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theStampsAreTheSameAfterARestartFromTheLog(final boolean parallelWrites) throws IOException {
        Files.createDirectories(dir.resolve("stages"));
        engine = new DatabaseEngine(walConfig(parallelWrites));
        createTableAndFunction();
        final List<Object> before = dataStamps();
        final String alteredBefore = lastAltered();
        failTheStatementAtItsCommit("INSERT INTO d.PUBLIC.x SELECT d.PUBLIC.fails_at_the_end()");
        assertEquals(before, dataStamps());
        assertEquals(alteredBefore, lastAltered());
        engine.shutdown();
        engine = new DatabaseEngine(walConfig(parallelWrites));
        assertEquals("1", rows());
        assertEquals(before.get(0), dataStamps().get(0), "the last data change");
        assertEquals(alteredBefore, lastAltered());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementTheLogCannotKeepMovesNothing(final boolean parallelWrites) throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        engine = new DatabaseEngine(walConfig(parallelWrites));
        createTableAndFunction();
        final List<Object> before = dataStamps();
        final String alteredBefore = lastAltered();
        // Every later append of the log fails, as on a disk that refuses writes.
        final Field walField = DatabaseEngine.class.getDeclaredField("wal");
        walField.setAccessible(true);
        final Object wal = walField.get(engine);
        final Field fileOutField = wal.getClass().getDeclaredField("fileOut");
        fileOutField.setAccessible(true);
        ((FileOutputStream) fileOutField.get(wal)).close();
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("INSERT INTO d.PUBLIC.x VALUES (2)");
            }
        });
        assertTrue(String.valueOf(refused.getMessage()).contains("WAL append failed"), refused.getMessage());
        assertEquals("1", rows());
        assertEquals(before, dataStamps());
        assertEquals(alteredBefore, lastAltered(), "the statement did not run against the table");
    }

    @Test
    public void takingAStatementBackLeavesWhatOtherStatementsMoved() {
        engine = new DatabaseEngine(config(false));
        createTableAndFunction();
        final Table x = table();
        final Instant before = x.getLastDml();
        final Instant first = before.plusMillis(5);
        final Instant second = before.plusMillis(9);
        x.markDmlRan(first);
        x.markDmlRan(second);
        // A statement that is not the last to have run against the table puts nothing back.
        x.forgetDmlRan(first);
        assertEquals(second, x.getLastDml());
        x.forgetDmlRan(second);
        assertEquals(first, x.getLastDml());
        // Two statements of a block may share an instant: the one taken back leaves the other's standing.
        x.markDmlRan(second);
        x.markDmlRan(second);
        x.forgetDmlRan(second);
        assertEquals(second, x.getLastDml());
        x.forgetDmlRan(null);
        assertEquals(second, x.getLastDml());
    }
}
