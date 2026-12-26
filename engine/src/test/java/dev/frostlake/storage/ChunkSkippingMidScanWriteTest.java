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

import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A table written while a filter on its clustering key reads it: the filter judges the chunks of the rows its scan
 * took, which no write reaches, so it answers what a filter reading every row answers - in an engine whose
 * statements wait for each other, and in one where a query reads beside a write and runs again when the rows it read
 * moved. The write of another session is played by a function the filter calls: on its first call it stores rows of
 * the key the filter asks for, and of another, in the table being read.
 */
public class ChunkSkippingMidScanWriteTest {

    /** The engine the function writes to, and how many times it has been called. */
    private static ConcurrentDatabaseEngine target;
    private static final AtomicInteger CALLS = new AtomicInteger();

    private ConcurrentDatabaseEngine skipping;
    private ConcurrentDatabaseEngine reading;

    /** What the filter's function does: on its first call, stores a row of key 3 and a row of key 0. */
    public static int poke(final int value) {
        if (CALLS.getAndIncrement() == 0) {
            final TableStorage storage = target.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T");
            storage.insert(new Row(Long.valueOf(90_000), Long.valueOf(3), Long.valueOf(1)));
            storage.insert(new Row(Long.valueOf(90_001), Long.valueOf(0), Long.valueOf(1)));
        }
        return value;
    }

    private static ConcurrentDatabaseEngine engine(final boolean parallelWrites, final boolean clustering) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_STORAGE_CLUSTERING, String.valueOf(clustering));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        final SessionContext session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (id INT, k INT, v INT) CLUSTER BY (k)", session);
        engine.execute("INSERT INTO t SELECT SEQ4(), FLOOR(SEQ4() / 1000), SEQ4() % 7"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 6000))", session);
        engine.execute("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { public static int f(int x) { "
            + "return dev.frostlake.storage.ChunkSkippingMidScanWriteTest.poke(x); } } $$", session);
        return engine;
    }

    @AfterEach
    public void tearDown() {
        if (skipping != null) {
            skipping.shutdown();
        }
        if (reading != null) {
            reading.shutdown();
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
            "SELECT COUNT(*), MAX(id) FROM t WHERE k = 3 AND poke(id) >= 0",
            "SELECT COUNT(*), MAX(id) FROM t WHERE k = 3",
            "SELECT COUNT(*), MAX(id) FROM t WHERE k = 0",
            "SELECT COUNT(*), MAX(id) FROM t WHERE k > 4 AND poke(id) >= 0"};
        for (final String sql : statements) {
            out.append(engine.executeQuery(sql, session).getRows().get(0).getValues()).append('\n');
        }
        return out.toString();
    }

    @Test
    public void whereStatementsWaitForEachOtherTheFilterAnswersTheRowsItsScanTook() {
        skipping = engine(false, true);
        reading = engine(false, false);
        final String answered = answers(skipping);
        assertEquals(answers(reading), answered);
        assertEquals("""
            [1000, 3999]
            [1001, 90000]
            [1001, 90001]
            [1000, 5999]
            """, answered);
    }

    @Test
    public void whereAQueryReadsBesideAWriteItRunsAgainOverTheRowsAsTheyStand() {
        skipping = engine(true, true);
        reading = engine(true, false);
        final String answered = answers(skipping);
        assertEquals(answers(reading), answered);
        assertEquals("""
            [1001, 90000]
            [1001, 90000]
            [1001, 90001]
            [1000, 5999]
            """, answered);
    }
}
