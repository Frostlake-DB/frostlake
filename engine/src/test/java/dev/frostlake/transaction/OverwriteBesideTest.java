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

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An INSERT OVERWRITE and a multi-table INSERT compute beside other sessions' statements
 * ({@code concurrency.parallelWrites}): each takes the data only to apply what it computed, and runs again where a
 * table it read was written meanwhile. The other session acts from inside a function the statement calls.
 */
public class OverwriteBesideTest {

    private static ConcurrentDatabaseEngine shared;
    private static SessionContext other;
    private static String otherStatement;
    private static final AtomicInteger CALLS = new AtomicInteger();

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the statement's function does on its first call: another session runs its statement, to the end. */
    public static int poke(final int value) {
        if (CALLS.getAndIncrement() == 0 && otherStatement != null) {
            final Thread acting = new Thread(new Runnable() {
                @Override
                public void run() {
                    shared.execute(otherStatement, other);
                }
            });
            acting.start();
            try {
                BoundedWait.join(acting);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        shared = engine;
        CALLS.set(0);
        otherStatement = null;
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE src (k INT)", session);
        engine.execute("CREATE TABLE snap (k INT)", session);
        engine.execute("CREATE TABLE first (k INT)", session);
        engine.execute("CREATE TABLE second (k INT)", session);
        engine.execute("INSERT INTO src VALUES (1), (2)", session);
        engine.execute("INSERT INTO snap VALUES (7), (8), (9)", session);
        engine.execute("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { "
            + "public static int f(int x) { return dev.frostlake.transaction.OverwriteBesideTest.poke(x); } } $$",
            session);
        other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private long number(final String sql) {
        return ((Number) engine.executeQuery(sql, session).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void anOverwriteTakesTheDataOnlyToApply() {
        final long settled = OptimisticWrite.settledCount();

        engine.execute("INSERT OVERWRITE INTO snap SELECT k FROM src", session);

        assertEquals(settled + 1, OptimisticWrite.settledCount(), "the statement computed beside the others");
        assertEquals(2L, number("SELECT COUNT(*) FROM snap"), "the table holds the source's rows alone");
        assertEquals(3L, number("SELECT SUM(k) FROM snap"));
    }

    @Test
    public void anOverwriteWhoseSourceWasWrittenMeanwhileRunsAgain() {
        otherStatement = "INSERT INTO src VALUES (3)";

        engine.execute("INSERT OVERWRITE INTO snap SELECT poke(k) FROM src", session);

        assertEquals(5, CALLS.get(), "the statement ran over two rows, then again over three");
        assertEquals(3L, number("SELECT COUNT(*) FROM snap"), "the table holds the source as the second run read it");
        assertEquals(6L, number("SELECT SUM(k) FROM snap"));
    }

    @Test
    public void anOverwriteEmptiesWhatAnotherSessionStoredBeforeItReadItsTarget() {
        otherStatement = "INSERT INTO snap VALUES (100)";

        engine.execute("INSERT OVERWRITE INTO snap SELECT poke(k) FROM src", session);

        assertEquals(2L, number("SELECT COUNT(*) FROM snap"), "the other session's row went with the rest");
        assertEquals(3L, number("SELECT SUM(k) FROM snap"));
    }

    @Test
    public void aMultiTableInsertTakesTheDataOnlyToApply() {
        final long settled = OptimisticWrite.settledCount();

        engine.execute("INSERT ALL INTO first INTO second (k) VALUES (k + 10) SELECT k FROM src", session);

        assertEquals(settled + 1, OptimisticWrite.settledCount(), "the statement computed beside the others");
        assertEquals(3L, number("SELECT SUM(k) FROM first"));
        assertEquals(23L, number("SELECT SUM(k) FROM second"));
    }

    @Test
    public void aMultiTableInsertWhoseSourceWasWrittenMeanwhileRunsAgain() {
        otherStatement = "INSERT INTO src VALUES (3)";

        engine.execute("INSERT ALL INTO first INTO second SELECT poke(k) k FROM src", session);

        assertEquals(5, CALLS.get(), "the statement ran over two rows, then again over three");
        assertEquals(3L, number("SELECT COUNT(*) FROM first"), "each target holds the second run's rows alone");
        assertEquals(3L, number("SELECT COUNT(*) FROM second"));
    }

    @Test
    public void aMultiTableOverwriteInATransactionIsUndoneByItsRollback() {
        engine.execute("INSERT INTO first VALUES (5)", session);

        engine.execute("BEGIN", session);
        engine.execute("INSERT OVERWRITE ALL INTO first INTO snap SELECT k FROM src", session);
        assertEquals(2L, number("SELECT COUNT(*) FROM first"), "the transaction reads its own overwrite");
        engine.execute("ROLLBACK", session);

        assertEquals(1L, number("SELECT COUNT(*) FROM first"), "the rows are back");
        assertEquals(3L, number("SELECT COUNT(*) FROM snap"));
    }
}
