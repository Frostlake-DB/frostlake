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
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.executor.operators.WhereOperator;
import dev.frostlake.http.SessionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An UPDATE, a DELETE and a MERGE leave unread the chunks of their target that the clustering key's statistics prove
 * hold no row for them, and write what they write where every row is read: the same rows, the same counts, the same
 * stream, the same refusals, beside another statement's write too.
 */
public class ClusteredWriteSkippingTest {

    private static ConcurrentDatabaseEngine target;
    private static final AtomicInteger CALLS = new AtomicInteger();

    private final List<ConcurrentDatabaseEngine> engines = new ArrayList<>();
    private SessionContext session;

    /** What a filter's function does: on its first call, stores a row of key 3 and one of key 0 in the table read. */
    public static int poke(final int value) {
        if (CALLS.getAndIncrement() == 0) {
            final TableStorage storage = target.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T");
            storage.insert(new Row(Long.valueOf(90_000), Long.valueOf(3), Long.valueOf(1)));
            storage.insert(new Row(Long.valueOf(90_001), Long.valueOf(0), Long.valueOf(1)));
        }
        return value;
    }

    private ConcurrentDatabaseEngine engine(final boolean parallelWrites, final boolean clustering) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_STORAGE_CLUSTERING, String.valueOf(clustering));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        engines.add(engine);
        session = engine.createSession();
        run(engine, "CREATE DATABASE d");
        run(engine, "USE d.PUBLIC");
        run(engine, "CREATE TABLE t (id INT, k INT, v INT) CLUSTER BY (k)");
        run(engine, "INSERT INTO t SELECT SEQ4(), FLOOR(SEQ4() / 1000), SEQ4() % 7"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 10240))");
        run(engine, "CREATE TABLE src AS SELECT SEQ4() * 100 AS id, SEQ4() AS n FROM TABLE(GENERATOR(ROWCOUNT => 60))");
        run(engine, "CREATE STREAM st ON TABLE t");
        run(engine, "CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ class P {"
            + " public static int f(int x) { return dev.frostlake.storage.ClusteredWriteSkippingTest.poke(x); } } $$");
        return engine;
    }

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine engine : engines) {
            engine.shutdown();
        }
    }

    /** A statement's rows, or its refusal. */
    private String run(final ConcurrentDatabaseEngine engine, final String sql) {
        try {
            final StringBuilder out = new StringBuilder();
            final ExecutionResult result = engine.execute(sql, session);
            if (!result.isSuccess()) {
                return "REFUSED " + result.getErrorMessage();
            }
            for (final ResultSet rows : result.getResultSets()) {
                for (final Row row : rows.getRows()) {
                    out.append(row.getValues());
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    private String cost(final ConcurrentDatabaseEngine engine, final String sql) {
        final long read = ChunkSkipping.chunksRead();
        final long skipped = ChunkSkipping.chunksSkipped();
        final long evaluated = WhereOperator.rowsEvaluated();
        final String answer = run(engine, sql);
        return answer + " read=" + (ChunkSkipping.chunksRead() - read) + " skipped="
            + (ChunkSkipping.chunksSkipped() - skipped) + " rows=" + (WhereOperator.rowsEvaluated() - evaluated);
    }

    @Test
    public void aWriteReadsTheChunksThatMayHoldItsRows() {
        final ConcurrentDatabaseEngine engine = engine(false, true);
        assertEquals("[0] read=0 skipped=10 rows=0", cost(engine, "DELETE FROM t WHERE k = 77"));
        assertEquals("[1] read=2 skipped=8 rows=2048", cost(engine, "DELETE FROM t WHERE k = 3 AND id = 3500"));
        // The chunks from the one the row left on are new ones, and are known by the next statement all the same.
        assertEquals("[143, 0] read=2 skipped=8 rows=2048", cost(engine, "UPDATE t x SET v = 9 WHERE x.k = 8 AND x.v = 1"));
        assertEquals("[10] read=2 skipped=8 rows=0", cost(engine, "MERGE INTO t USING src s ON t.k = 2 AND t.id = s.id"
            + " WHEN MATCHED THEN UPDATE SET v = 50 + s.n"));
        assertEquals("[50] read=2 skipped=8 rows=0", cost(engine, "MERGE INTO t USING src s ON t.id = s.id AND t.k = 1"
            + " WHEN NOT MATCHED THEN INSERT (id, k) VALUES (s.id + 50000, 5)"));
        assertEquals("[1203, 143]", run(engine, "SELECT COUNT_IF(v >= 9 OR k = 5), COUNT_IF(k = 8 AND v = 9) FROM t"));
    }

    @Test
    public void aTransactionThatWroteTheTableReadsEveryRowOfIt() {
        final ConcurrentDatabaseEngine engine = engine(false, true);
        run(engine, "BEGIN");
        assertEquals("[1, 0] read=2 skipped=8 rows=2048", cost(engine, "UPDATE t SET k = 3 WHERE k = 7 AND id = 7001"));
        assertEquals("[1001] read=0 skipped=0 rows=10240", cost(engine, "DELETE FROM t WHERE k = 3"));
        run(engine, "ROLLBACK");
        assertEquals("[1000]", run(engine, "SELECT COUNT(*) FROM t WHERE k = 3"));
    }

    @Test
    public void aRowAccessPolicyIsAskedOfEveryRow() {
        final ConcurrentDatabaseEngine engine = engine(false, true);
        run(engine, "CREATE ROW ACCESS POLICY p AS (x INT) RETURNS BOOLEAN -> x <> 1");
        run(engine, "ALTER TABLE t ADD ROW ACCESS POLICY p ON (v)");
        // The policy judges every row, the filter those it lets through.
        assertEquals("[857] read=0 skipped=0 rows=19017", cost(engine, "DELETE FROM t WHERE k = 3"));
    }

    @Test
    public void everyWriteWritesWhatItWritesWhereEveryRowIsRead() {
        for (final boolean parallelWrites : new boolean[] {false, true}) {
            final ConcurrentDatabaseEngine skipping = engine(parallelWrites, true);
            final SessionContext skippingSession = session;
            final ConcurrentDatabaseEngine reading = engine(parallelWrites, false);
            final SessionContext readingSession = session;
            final long skipped = ChunkSkipping.chunksSkipped();
            final Random random = new Random(parallelWrites ? 5 : 3);
            for (int i = 0; i < 60; i++) {
                final String sql = statement(random);
                session = skippingSession;
                final String one = run(skipping, sql) + state(skipping);
                session = readingSession;
                assertEquals(run(reading, sql) + state(reading), one, sql);
            }
            assertTrue(ChunkSkipping.chunksSkipped() - skipped > 100);
        }
    }

    private String state(final ConcurrentDatabaseEngine engine) {
        return run(engine, "SELECT COUNT(*), HASH_AGG(*) FROM t")
            + run(engine, "SELECT METADATA$ACTION, METADATA$ISUPDATE, COUNT(*), HASH_AGG(id, k, v) FROM st GROUP BY 1, 2 ORDER BY 1, 2");
    }

    private static String statement(final Random random) {
        final int key = random.nextInt(12) - 1;
        final String[] keys = {"k = " + key, "k > " + key, "k BETWEEN " + key + " AND 4", "k IN (" + key + ", 2)",
            "v >= 0 AND k = " + key, "10 / (v - 6) < 0 AND k = " + key, "k = " + key + " AND 10 / (v - 6) < 0", "k IS NULL",
            "k <= " + key + " AND id IN (SELECT id FROM src)"};
        final String where = keys[random.nextInt(keys.length)];
        switch (random.nextInt(6)) {
            case 0:
                return "DELETE FROM t WHERE " + where + " AND id % 5 = 0";
            case 1:
                return "UPDATE t SET v = v + 1 WHERE " + where;
            case 2:
                return "UPDATE t SET k = k + 1, v = 60 / (id - 2500) WHERE " + where + " AND id > 2000";
            case 3:
                return "MERGE INTO t USING src s ON t.k = " + key + " AND t.id = s.id WHEN MATCHED AND s.n % 2 = 0 THEN DELETE"
                    + " WHEN MATCHED THEN UPDATE SET v = s.n WHEN NOT MATCHED AND s.n < 3 THEN INSERT VALUES (s.id, 9, s.n)";
            case 4:
                return "MERGE INTO t USING (SELECT 1 AS n) s ON t.k > " + key + " AND t.v = s.n WHEN MATCHED THEN UPDATE SET v = 0";
            default:
                return "INSERT INTO t SELECT id + 20000, k, v FROM t WHERE k = " + key + " AND id < 20000";
        }
    }

    @Test
    public void besideAnothersWriteTheRowsWrittenAreThoseOfEveryRowRead() {
        for (final boolean parallelWrites : new boolean[] {false, true}) {
            final String[] answers = new String[2];
            for (int i = 0; i < 2; i++) {
                final ConcurrentDatabaseEngine engine = engine(parallelWrites, i == 0);
                target = engine;
                CALLS.set(0);
                answers[i] = run(engine, "UPDATE t SET v = 100 WHERE k = 3 AND poke(id) >= 0")
                    + run(engine, "SELECT COUNT(*), MAX(id) FROM t WHERE v = 100");
                CALLS.set(0);
                answers[i] += run(engine, "DELETE FROM t WHERE k = 0 AND poke(id) >= 0")
                    + run(engine, "SELECT COUNT(*), COUNT_IF(k = 0) FROM t");
            }
            assertEquals(answers[1], answers[0], "parallel writes: " + parallelWrites);
        }
    }
}
