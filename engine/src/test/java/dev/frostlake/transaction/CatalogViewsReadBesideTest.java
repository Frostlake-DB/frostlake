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
import dev.frostlake.executor.ParallelReadRequest;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A query of an INFORMATION_SCHEMA view that lists the catalog reads without holding the engine's data
 * ({@code concurrency.parallelWrites}): another session's statement applies its changes while the query runs. A
 * table's count of rows is noted as the rows a query reads are, so a query that listed it before the table was
 * written runs again. The other session acts from inside a function the query calls.
 */
public class CatalogViewsReadBesideTest {

    private static final long PATIENCE_SECONDS = 10;

    private static ConcurrentDatabaseEngine shared;
    private static SessionContext other;
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static volatile boolean applied;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the query's function does on its first call: another session stores a row, to the end. */
    public static long poke(final long value) {
        if (CALLS.getAndIncrement() == 0) {
            final Thread acting = new Thread(new Runnable() {
                @Override
                public void run() {
                    shared.execute("INSERT INTO t VALUES (9)", other);
                }
            });
            acting.start();
            try {
                acting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            applied = !acting.isAlive();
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
        applied = false;
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2)", session);
        engine.execute("CREATE FUNCTION poke(x NUMBER) RETURNS NUMBER LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { "
            + "public static long f(long x) { return dev.frostlake.transaction.CatalogViewsReadBesideTest.poke(x); } "
            + "} $$", session);
        other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private boolean besideRows(final String sql) {
        return ParallelReadRequest.candidate(sql)
            && ParallelReadRequest.reachesRowsOnly(engine.getEngine().getCatalog(), sql, null, "D", "PUBLIC");
    }

    @Test
    public void theViewsThatListTheCatalogAreReadAsTablesAre() {
        assertTrue(besideRows("SELECT table_name FROM INFORMATION_SCHEMA.TABLES"));
        assertTrue(besideRows("SELECT * FROM d.information_schema.columns WHERE table_name = 'T'"));
        assertTrue(besideRows("SELECT c.constraint_name FROM information_schema.table_constraints c "
            + "JOIN information_schema.tables t ON t.table_name = c.table_name"));
        assertTrue(besideRows("SELECT * FROM INFORMATION_SCHEMA.SCHEMATA"));
        assertTrue(besideRows("SELECT * FROM INFORMATION_SCHEMA.DATABASES"));
        assertTrue(besideRows("SELECT * FROM INFORMATION_SCHEMA.VIEWS"));
        assertTrue(besideRows("SELECT * FROM INFORMATION_SCHEMA.REFERENTIAL_CONSTRAINTS"));
    }

    @Test
    public void whatReadsMoreOfTheEngineHoldsTheData() {
        assertFalse(besideRows("SELECT * FROM INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION"));
        assertFalse(besideRows("SELECT * FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY())"));
        assertFalse(besideRows("SELECT * FROM INFORMATION_SCHEMA.SEQUENCES"));
        assertFalse(besideRows("SELECT * FROM INFORMATION_SCHEMA.TABLES t, INFORMATION_SCHEMA.STAGES s"));
        assertFalse(besideRows("SELECT * FROM \"INFORMATION_SCHEMA\".TABLES"));
        assertFalse(besideRows("SELECT * FROM SNOWFLAKE.INFORMATION_SCHEMA.TABLES"));
        assertFalse(besideRows("SELECT * FROM SNOWFLAKE.ACCOUNT_USAGE.TABLES"));
        assertFalse(ParallelReadRequest.reachesRowsOnly(engine.getEngine().getCatalog(), "SELECT * FROM TABLES", null,
            "D", "INFORMATION_SCHEMA"), "a session whose current schema is the engine's own names its views bare");
    }

    @Test
    public void aStatementAppliesWhileAQueryListsColumns() {
        final Object listed = engine.executeQuery(
            "SELECT poke(ordinal_position) FROM INFORMATION_SCHEMA.COLUMNS WHERE table_name = 'T'", session)
            .getRows().get(0).getValues().get(0);

        assertTrue(applied, "the other session's statement applied while the query ran");
        assertEquals(1L, ((Number) listed).longValue());
        assertEquals(1, CALLS.get(), "the query ran once: it read nothing the statement wrote");
    }

    @Test
    public void aQueryThatListedACountOfRowsRunsAgainWhenTheTableIsWritten() {
        final Object listed = engine.executeQuery(
            "SELECT poke(row_count) FROM INFORMATION_SCHEMA.TABLES WHERE table_name = 'T'", session)
            .getRows().get(0).getValues().get(0);

        assertTrue(applied, "the other session's statement applied while the query ran");
        assertEquals(3L, ((Number) listed).longValue(), "the answer is the count the second run read");
        assertEquals(2, CALLS.get(), "the query ran again");
    }
}
