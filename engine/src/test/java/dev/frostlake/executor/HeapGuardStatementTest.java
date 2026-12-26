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
package dev.frostlake.executor;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.http.SessionContext;
import dev.frostlake.types.NumericType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement stopped as the heap fills ends as a canceled one does: refused in words that say why, what it changed
 * undone, its locks let go, its session's transaction and its session going on - and after a restart nothing of it is
 * there. The heap fills by hand: a function of the statement says what a collection left as it reads the second row.
 */
public class HeapGuardStatementTest {

    private static final String REFUSAL = "SQL execution canceled: the server had 95% of its 1000 MB of memory in use"
        + " and this statement held the most, about 950 MB. Give the server more memory (-Xmx), or have such a"
        + " statement refused earlier with query.memory.limitMb; query.memory.guard and query.memory.guardPercent"
        + " govern this stop.";

    private final HeapByHand heap = new HeapByHand();
    private final HeapGuard guard = new HeapGuard(heap);
    private HeapGuard displaced;
    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    @AfterEach
    public void tearDown() {
        engine.shutdown();
        HeapGuard.use(displaced);
    }

    private void open(final Properties properties) {
        displaced = HeapGuard.use(guard);
        reopen(properties);
    }

    private void reopen(final Properties properties) {
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        engine.getEngine().getFunctionRegistry().register(new BuiltInFunction("FILL", NumericType.INTEGER) {
            @Override
            public Object evaluate(final List<Object> args) {
                if (Integer.valueOf(2).equals(((Number) args.get(0)).intValue())) {
                    heap.leaves(guard, 0, true);
                    heap.allocates(Thread.currentThread().getId(), 950);
                    heap.leaves(guard, 950, true);
                }
                return args.get(0);
            }

            @Override
            public int getMinArgCount() {
                return 1;
            }

            @Override
            public int getMaxArgCount() {
                return 1;
            }
        });
        session = engine.createSession();
    }

    private static Properties besideOthers(final boolean beside) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(beside));
        return properties;
    }

    private void start(final Properties properties) {
        open(properties);
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("ALTER SESSION SET MULTI_STATEMENT_COUNT = 0", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("CREATE TABLE u (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2), (3)", session);
    }

    private RuntimeException isStopped(final String sql) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql, session);
            }
        }, sql);
        assertEquals(REFUSAL, refused.getMessage(), sql);
        assertFalse(HeapGuard.isStopping(), sql);
        return refused;
    }

    private String rows(final String table) {
        return String.valueOf(engine.executeQuery("SELECT LISTAGG(k, ',') WITHIN GROUP (ORDER BY k) FROM d.public."
            + table, engine.createSession()).getRows().get(0).getValue(0));
    }

    private void everyWriteIsUndone(final boolean beside) {
        start(besideOthers(beside));
        isStopped("UPDATE t SET k = FILL(k) + 100");
        isStopped("DELETE FROM t WHERE FILL(k) > 0");
        isStopped("INSERT INTO t SELECT FILL(k) + 100 FROM t ORDER BY k");
        isStopped("INSERT ALL INTO t VALUES (v) INTO u VALUES (v) SELECT FILL(k) + 100 AS v FROM t ORDER BY k");
        isStopped("MERGE INTO t USING (SELECT k FROM t) s ON t.k = s.k WHEN MATCHED THEN"
            + " UPDATE SET k = FILL(s.k) + 100");
        isStopped("CREATE TABLE made AS SELECT FILL(k) AS k FROM t");
        isStopped("SELECT FILL(k) FROM t ORDER BY k");
        assertEquals("1,2,3", rows("t"));
        assertEquals("", rows("u"));
        assertEquals(0, engine.executeQuery("SHOW TABLES LIKE 'MADE' IN d.public", session).getRows().size());
        assertTrue(engine.getEngine().getTransactionManager().getActiveTransactions().isEmpty());
        engine.execute("INSERT INTO t VALUES (4)", session);
        engine.execute("UPDATE d.public.t SET k = k + 10", engine.createSession());
        assertEquals("11,12,13,14", rows("t"));
    }

    @Test
    public void everyWriteIsUndoneOneRequestAtATime() {
        everyWriteIsUndone(false);
    }

    @Test
    public void everyWriteIsUndoneBesideOthers() {
        everyWriteIsUndone(true);
    }

    private void aTransactionKeepsWhatItDidBefore(final boolean beside) {
        start(besideOthers(beside));
        engine.execute("BEGIN", session);
        engine.execute("INSERT INTO t VALUES (4)", session);
        isStopped("UPDATE t SET k = FILL(k) + 100");
        assertTrue(session.isInTransaction());
        engine.execute("COMMIT", session);
        assertEquals("1,2,3,4", rows("t"));
    }

    @Test
    public void aTransactionKeepsWhatItDidBeforeOneRequestAtATime() {
        aTransactionKeepsWhatItDidBefore(false);
    }

    @Test
    public void aTransactionKeepsWhatItDidBeforeBesideOthers() {
        aTransactionKeepsWhatItDidBefore(true);
    }

    @Test
    public void noHandlerOfABlockGoesOnPastIt() {
        start(besideOthers(false));
        isStopped("EXECUTE IMMEDIATE $$ BEGIN INSERT INTO u VALUES (1); UPDATE t SET k = FILL(k) + 100;"
            + " INSERT INTO u VALUES (2); EXCEPTION WHEN OTHER THEN INSERT INTO u VALUES (3); RETURN 'caught'; END $$");
        assertEquals("1,2,3", rows("t"));
        // What the block committed before stands, as when it is canceled.
        assertEquals("1", rows("u"));
    }

    @Test
    public void aClientReadsACanceledStatementsCode() {
        start(besideOthers(false));
        final RuntimeException refused = isStopped("SELECT FILL(k) FROM t");
        assertInstanceOf(StatementCanceledException.class, refused);
        assertEquals(StatementCanceledException.CANCEL_CODE, ((StatementCanceledException) refused).getCode());
        assertEquals(Integer.valueOf(StatementCanceledException.CANCEL_CODE),
            StatementCanceledException.codeOf(refused.getMessage()));
    }

    @Test
    public void workThatRunsToItsEndIsNotStopped() {
        start(besideOthers(false));
        final StatementCancellation before = StatementCancellation.begin(0, null);
        final GuardedStatement statement = guard.watch(StatementCancellation.pinned(), 90, 1,
            Thread.currentThread().getId());
        final StatementCancellation committing = StatementCancellation.beginWhole();
        heap.allocates(Thread.currentThread().getId(), 950);
        heap.leaves(guard, 950, true);
        assertFalse(HeapGuard.isStopping());
        // One stopped just before it began to commit is stopped once that is done.
        StatementCancellation.endWhole(committing);
        heap.leaves(guard, 950, true);
        final StatementCancellation again = StatementCancellation.beginWhole();
        StatementCancellation.check();
        StatementCancellation.endWhole(again);
        assertThrows(StatementCanceledException.class, new Executable() {
            @Override
            public void execute() {
                StatementCancellation.check();
            }
        });
        HeapGuard.ended(statement);
        StatementCancellation.end(before);
    }

    private void nothingOfItIsThereAfterARestart(final Path directory, final boolean beside) throws IOException {
        Files.createDirectories(directory.resolve("stages"));
        final Properties properties = besideOthers(beside);
        properties.setProperty(EngineConfig.PROP_DATA_DIRECTORY, directory.toString());
        start(properties);
        isStopped("UPDATE t SET k = FILL(k) + 100");
        isStopped("INSERT ALL INTO t VALUES (v) INTO u VALUES (v) SELECT FILL(k) + 100 AS v FROM t ORDER BY k");
        engine.execute("BEGIN", session);
        engine.execute("INSERT INTO t VALUES (4)", session);
        isStopped("UPDATE t SET k = FILL(k) + 100");
        engine.execute("COMMIT", session);
        engine.shutdown();
        reopen(properties);
        assertEquals("1,2,3,4", rows("t"));
        assertEquals("", rows("u"));
    }

    @Test
    public void nothingOfItIsThereAfterARestartOneRequestAtATime(@TempDir final Path directory) throws IOException {
        nothingOfItIsThereAfterARestart(directory, false);
    }

    @Test
    public void nothingOfItIsThereAfterARestartBesideOthers(@TempDir final Path directory) throws IOException {
        nothingOfItIsThereAfterARestart(directory, true);
    }
}
