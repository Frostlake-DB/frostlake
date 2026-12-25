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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.executor.operators.WhereOperator;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a filter on a clustering key costs: the chunks of the scan it reads and the rows it evaluates. The table
 * here holds 10,240 rows in ten chunks of 1,024, written in the order of its keys: {@code k} takes the values 0 to
 * 9 over 1,000 rows each and 10 over the last 240, so every chunk holds two values of it; {@code c} takes the
 * values 0 to 4 over 2,048 rows each, so every chunk holds one.
 */
public class ChunkSkippingCostTest extends BaseDatabaseTest {

    private static final int ROWS = 10_240;

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "counts what the engine's own scan reads");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS cw");
        engine.execute("CREATE TABLE t (id INT, k INT, c INT, name VARCHAR, v INT) CLUSTER BY (k, c, name)");
        engine.execute("INSERT INTO t SELECT SEQ4(), FLOOR(SEQ4() / 1000), FLOOR(SEQ4() / 2048),"
            + " 'n' || LPAD(FLOOR(SEQ4() / 1000), 2, '0'), SEQ4() % 7 FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
    }

    /** Runs a query and answers its first cell with the chunks its filters read and skipped and the rows evaluated. */
    private String cost(final String sql) {
        final long read = ChunkSkipping.chunksRead();
        final long skipped = ChunkSkipping.chunksSkipped();
        final long evaluated = WhereOperator.rowsEvaluated();
        final Object answer = engine.executeQuery(sql).getRows().get(0).getValue(0);
        return answer + " read=" + (ChunkSkipping.chunksRead() - read) + " skipped="
            + (ChunkSkipping.chunksSkipped() - skipped) + " rows=" + (WhereOperator.rowsEvaluated() - evaluated);
    }

    @Test
    public void anEqualityReadsTheChunksThatMayHoldTheValue() {
        // Key 3 lies in rows 3000-3999: chunks 2 (2048-3071) and 3 (3072-4095).
        assertEquals("1000 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE k = 3"));
        assertEquals("1000 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE 3 = k"));
        assertEquals("0 read=0 skipped=10 rows=0", cost("SELECT COUNT(*) FROM t WHERE k = 77"));
        assertEquals("240 read=1 skipped=9 rows=1024", cost("SELECT COUNT(*) FROM t WHERE k = 10"));
        assertEquals("1000 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE name = 'n03'"));
    }

    @Test
    public void aRangeReadsTheChunksItOverlaps() {
        assertEquals("2000 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE k < 2"));
        assertEquals("3000 read=3 skipped=7 rows=3072", cost("SELECT COUNT(*) FROM t WHERE k <= 2"));
        assertEquals("1240 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE k > 8"));
        assertEquals("1240 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE k >= 9"));
        assertEquals("1240 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE 8 < k"));
        assertEquals("1000 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE k > 2 AND k < 4"));
        assertEquals("2000 read=3 skipped=7 rows=3072", cost("SELECT COUNT(*) FROM t WHERE name >= 'n05' AND name < 'n07'"));
    }

    @Test
    public void aChunkOfOneValueIsJudgedByItsFirstRowWhateverTheComparison() {
        assertEquals("4096 read=4 skipped=6 rows=4096", cost("SELECT COUNT(*) FROM t WHERE c IN (3, 4)"));
        assertEquals("8192 read=8 skipped=2 rows=8192", cost("SELECT COUNT(*) FROM t WHERE c <> 0"));
        assertEquals("4096 read=4 skipped=6 rows=4096", cost("SELECT COUNT(*) FROM t WHERE c BETWEEN 1 AND 2"));
        assertEquals("4096 read=4 skipped=6 rows=4096", cost("SELECT COUNT(*) FROM t WHERE c NOT BETWEEN 1 AND 3"));
        assertEquals("6144 read=6 skipped=4 rows=6144", cost("SELECT COUNT(*) FROM t WHERE c NOT IN (1, 3)"));
        // A number compared with a text is converted: the comparison answers for each chunk of one value.
        assertEquals("2048 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE c = '3'"));
        // Where the chunks hold several values, only a comparison that orders plainly is judged by their bounds.
        assertEquals("1000 read=10 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM t WHERE k = '3'"));
        assertEquals("2240 read=10 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM t WHERE k IN (9, 10, 0)"));
    }

    @Test
    public void onlyTheLeadingConjunctsOnTheKeySkip() {
        assertEquals("143 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE k = 3 AND v = 1"));
        assertEquals("143 read=2 skipped=8 rows=2048",
            cost("SELECT COUNT(*) FROM t WHERE k = 3 AND name = 'n03' AND v = 1"));
        // A conjunct that is not on the key comes first and may fault for a row: every row evaluates it.
        assertEquals("143 read=0 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM t WHERE 7 / (v + 1) = 3.5 AND k = 3"));
        assertEquals("143 read=0 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM t WHERE v = '1' AND k = 3"));
        assertEquals("143 read=0 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM t WHERE MOD(id, 7) = 1 AND k = 3"));
        assertEquals("2320 read=0 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM t WHERE k = 3 OR v = 1"));
        assertEquals("1000 read=0 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM t WHERE k + 0 = 3"));
    }

    @Test
    public void aConjunctOnTheKeyBehindOnesThatFaultForNoRowSkips() {
        assertEquals("143 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t WHERE v = 1 AND k = 3"));
        assertEquals("143 read=2 skipped=8 rows=2048",
            cost("SELECT COUNT(*) FROM t WHERE id IS NOT NULL AND v < 2 AND 0 < v AND k = 3"));
    }

    @Test
    public void aDateOrATimestampKeyThatGrowsIsJudgedByItsBounds() {
        engine.execute("CREATE TABLE days (id INT, d DATE, ts TIMESTAMP_NTZ, tz TIMESTAMP_TZ) CLUSTER BY (d, ts, tz)");
        // 100 rows a day: a chunk holds ten or eleven days.
        engine.execute("INSERT INTO days SELECT SEQ4(), DATEADD(day, FLOOR(SEQ4() / 100), '2026-01-01'::DATE),"
            + " DATEADD(minute, SEQ4(), '2026-01-01'::TIMESTAMP_NTZ),"
            + " DATEADD(minute, SEQ4(), '2026-01-01 00:00:00 +0000'::TIMESTAMP_TZ)"
            + " FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
        assertEquals("100 read=1 skipped=9 rows=1024", cost("SELECT COUNT(*) FROM days WHERE d = '2026-01-02'::DATE"));
        assertEquals("240 read=1 skipped=9 rows=1024",
            cost("SELECT COUNT(*) FROM days WHERE d > '2026-04-12'::DATE - INTERVAL '2 day'"));
        assertEquals("1000 read=1 skipped=9 rows=1024",
            cost("SELECT COUNT(*) FROM days WHERE ts < '2026-01-01 16:40:00'::TIMESTAMP_NTZ"));
        assertEquals("100 read=1 skipped=9 rows=1024", cost("SELECT COUNT(*) FROM days WHERE id > -1"
            + " AND ts >= CAST('2026-01-01 03:00:00' AS TIMESTAMP_NTZ) - INTERVAL '1 HOUR'"
            + " AND ts < '2026-01-01 03:40:00'::TIMESTAMP_NTZ"));
        // A text and a zoned timestamp are converted by the comparison, and are read.
        assertEquals("100 read=10 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM days WHERE d = '2026-01-02'"));
        assertEquals("60 read=10 skipped=0 rows=10240",
            cost("SELECT COUNT(*) FROM days WHERE tz < '2026-01-01 01:00:00 +0000'::TIMESTAMP_TZ"));
    }

    @Test
    public void aFilterInACommonTableExpressionADerivedTableOrUnderAnAliasSkipsToo() {
        assertEquals("1000 read=2 skipped=8 rows=2048",
            cost("WITH c AS (SELECT * FROM t WHERE k = 3) SELECT COUNT(*) FROM c"));
        assertEquals("143 read=2 skipped=8 rows=3048",
            cost("WITH c AS (SELECT * FROM t WHERE k = 3) SELECT COUNT(*) FROM c WHERE v = 1"));
        assertEquals("1000 read=2 skipped=8 rows=2048",
            cost("SELECT COUNT(*) FROM (SELECT * FROM t WHERE k = 3) d"));
        // Under an alias the filter's own evaluator judges the chunks of one value, and no chunk by its bounds.
        assertEquals("2048 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM t x WHERE x.c = 3"));
        assertEquals("1000 read=10 skipped=0 rows=10240", cost("SELECT COUNT(*) FROM t x WHERE x.k = 3"));
    }

    @Test
    public void rowsWrittenSinceTheLastStatementAreRead() {
        engine.execute("BEGIN");
        engine.execute("INSERT INTO t VALUES (90000, 3, 1, 'n03', 1)");
        // Inside the transaction the scan is the stored rows with the transaction's own laid over: read whole.
        assertEquals("1001 read=0 skipped=0 rows=10241", cost("SELECT COUNT(*) FROM t WHERE k = 3"));
        engine.execute("COMMIT");
        // The row stands in an eleventh chunk, of one row.
        assertEquals("1001 read=3 skipped=8 rows=2049", cost("SELECT COUNT(*) FROM t WHERE k = 3"));
        engine.execute("UPDATE t SET k = 77 WHERE id = 5000");
        assertEquals("1 read=1 skipped=10 rows=1024", cost("SELECT COUNT(*) FROM t WHERE k = 77"));
        // The rows of keys 2 and 4 now meet in one chunk, whose bounds cannot tell that it holds no 3.
        engine.execute("DELETE FROM t WHERE k = 3");
        assertEquals("0 read=1 skipped=9 rows=1024", cost("SELECT COUNT(*) FROM t WHERE k = 3"));
        engine.execute("TRUNCATE TABLE t");
        assertEquals("0 read=0 skipped=0 rows=0", cost("SELECT COUNT(*) FROM t WHERE k = 3"));
    }

    @Test
    public void aDynamicTableSkipsTheChunksOfItsLastRefresh() {
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = cw CLUSTER BY (k)"
            + " AS SELECT id, k, c, name, v FROM t");
        assertEquals("1000 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM dt WHERE k = 3"));
        assertEquals("143 read=2 skipped=8 rows=3048",
            cost("WITH c AS (SELECT * FROM dt WHERE k = 3) SELECT COUNT(*) FROM c WHERE v = 1"));
        assertEquals("1240 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM dt WHERE k > 8"));
        // The table reads what its last refresh left, whatever was written to its input since.
        engine.execute("DELETE FROM t WHERE k = 3");
        assertEquals("1000 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM dt WHERE k = 3"));
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        assertEquals("0 read=1 skipped=9 rows=1024", cost("SELECT COUNT(*) FROM dt WHERE k = 3"));
        assertEquals("1000 read=2 skipped=8 rows=2048", cost("SELECT COUNT(*) FROM dt WHERE k = 4"));
    }

    @Test
    public void switchedOffEveryRowIsEvaluated() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_STORAGE_CLUSTERING, "false");
        final DatabaseEngine plain = new DatabaseEngine(config);
        try {
            plain.execute("CREATE DATABASE d");
            plain.execute("USE d.PUBLIC");
            plain.execute("CREATE TABLE t (id INT, k INT) CLUSTER BY (k)");
            plain.execute("INSERT INTO t SELECT SEQ4(), FLOOR(SEQ4() / 1000) FROM TABLE(GENERATOR(ROWCOUNT => 5000))");
            final long read = ChunkSkipping.chunksRead() + ChunkSkipping.chunksSkipped();
            final long evaluated = WhereOperator.rowsEvaluated();
            assertEquals(1000L, ((Number) plain.executeQuery("SELECT COUNT(*) FROM t WHERE k = 3").getRows().get(0)
                .getValue(0)).longValue());
            assertEquals(0L, ChunkSkipping.chunksRead() + ChunkSkipping.chunksSkipped() - read);
            assertEquals(5000L, WhereOperator.rowsEvaluated() - evaluated);
        } finally {
            plain.shutdown();
        }
    }
}
