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
package dev.frostlake.storage;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A row stored while a query's filter reads the table - a function the filter calls stores it - on an engine that
 * shares stored cell values and on one that does not: the statements answer the same on both, where statements
 * wait for each other and where a query reads beside a write and runs again.
 */
public class SharedCellsMidScanWriteTest {

    /** The engine the function writes to, and how many times it has been called. */
    private static ConcurrentDatabaseEngine target;
    private static final AtomicInteger CALLS = new AtomicInteger();

    private ConcurrentDatabaseEngine sharing;
    private ConcurrentDatabaseEngine plain;

    /** What the filter's function does: on its first call, stores two rows of values the table holds already. */
    public static int poke(final int value) {
        if (CALLS.getAndIncrement() == 0) {
            final TableStorage storage = target.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T");
            storage.insert(new Row(Long.valueOf(90_000), new String("ACTIVE"), LocalDateTime.of(2024, 1, 1, 3, 0)));
            storage.insert(new Row(Long.valueOf(90_001), new String("INACTIVE"), LocalDateTime.of(2024, 1, 1, 0, 0)));
        }
        return value;
    }

    private static ConcurrentDatabaseEngine engine(final boolean parallelWrites, final boolean sharedCells) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_STORAGE_SHARED_CELLS, String.valueOf(sharedCells));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        final SessionContext session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (id INT, state VARCHAR, seen TIMESTAMP_NTZ)", session);
        engine.execute("INSERT INTO t SELECT SEQ4(), IFF(SEQ4() % 3 = 0, 'ACTIVE', 'INACTIVE'),"
            + " DATEADD('hour', SEQ4() % 4, '2024-01-01'::TIMESTAMP_NTZ)"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 6000))", session);
        engine.execute("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { public static int f(int x) { "
            + "return dev.frostlake.storage.SharedCellsMidScanWriteTest.poke(x); } } $$", session);
        return engine;
    }

    @AfterEach
    public void tearDown() {
        if (sharing != null) {
            sharing.shutdown();
        }
        if (plain != null) {
            plain.shutdown();
        }
    }

    /** The statements' answers on one engine, the function writing to it while the first one reads. */
    private static String answers(final ConcurrentDatabaseEngine engine) {
        target = engine;
        CALLS.set(0);
        final SessionContext session = engine.createSession();
        engine.execute("USE d.PUBLIC", session);
        final StringBuilder out = new StringBuilder();
        final String[] statements = {
            "SELECT COUNT(*), MAX(id) FROM t WHERE state = 'ACTIVE' AND seen >= '2024-01-01 03:00:00' AND poke(id) >= 0",
            "SELECT COUNT(*), MAX(id) FROM t WHERE state = 'ACTIVE' AND seen >= '2024-01-01 03:00:00'",
            "SELECT COUNT(*), MAX(id) FROM t WHERE state = 'INACTIVE' AND seen = '2024-01-01 00:00:00'",
            "SELECT state, seen, COUNT(*) FROM t WHERE id >= 5990 AND poke(id) >= 0 GROUP BY 1, 2 ORDER BY 1, 2"};
        for (final String sql : statements) {
            for (final Row row : engine.executeQuery(sql, session).getRows()) {
                out.append(row.getValues());
            }
            out.append('\n');
        }
        return out.toString();
    }

    @Test
    public void whereStatementsWaitForEachOtherTheFilterAnswersTheRowsItsScanTook() {
        sharing = engine(false, true);
        plain = engine(false, false);
        final String answered = answers(sharing);
        assertEquals(answers(plain), answered);
        assertEquals("""
            [500, 5991]
            [501, 90000]
            [1001, 90001]
            [ACTIVE, 2024-01-01T01:00, 1][ACTIVE, 2024-01-01T02:00, 1][ACTIVE, 2024-01-01T03:00, 2]\
            [INACTIVE, 2024-01-01T00:00, 3][INACTIVE, 2024-01-01T01:00, 1][INACTIVE, 2024-01-01T02:00, 2]\
            [INACTIVE, 2024-01-01T03:00, 2]
            """, answered);
    }

    @Test
    public void whereAQueryReadsBesideAWriteItRunsAgainOverTheRowsAsTheyStand() {
        sharing = engine(true, true);
        plain = engine(true, false);
        final String answered = answers(sharing);
        assertEquals(answers(plain), answered);
        assertEquals("""
            [501, 90000]
            [501, 90000]
            [1001, 90001]
            [ACTIVE, 2024-01-01T01:00, 1][ACTIVE, 2024-01-01T02:00, 1][ACTIVE, 2024-01-01T03:00, 2]\
            [INACTIVE, 2024-01-01T00:00, 3][INACTIVE, 2024-01-01T01:00, 1][INACTIVE, 2024-01-01T02:00, 2]\
            [INACTIVE, 2024-01-01T03:00, 2]
            """, answered);
    }
}
