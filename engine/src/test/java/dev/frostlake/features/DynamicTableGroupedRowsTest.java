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
package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.executor.operators.WhereOperator;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.metastore.model.GroupedRows;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowsCopiedOnRead;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A dynamic table with a clustering key lays the rows of its last refresh out grouped by the key for the reads
 * filtered on it, so that a key value's rows stand in few chunks: the rows are those its refresh left, a read of
 * one key value answers them in the order the refresh left them in, and every read that is not filtered on the key
 * reads the refresh's own list. The input here holds 10,240 rows whose key {@code k} takes five values in turn, so
 * every chunk of the refresh's list holds all five.
 */
public class DynamicTableGroupedRowsTest extends BaseDatabaseTest {

    private static final int ROWS = 10_240;
    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = cw REFRESH_MODE = INCREMENTAL";

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "counts what the engine's own scan reads");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS cw");
        engine.execute("CREATE TABLE t (id INT, k INT, g VARCHAR, v INT)");
        engine.execute("INSERT INTO t SELECT SEQ4(), SEQ4() % 5, 'g' || (FLOOR(SEQ4() / 5) % 4), SEQ4() % 7"
            + " FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
        engine.execute("CREATE DYNAMIC TABLE dt" + OPTIONS + " CLUSTER BY (k) AS SELECT id, k, g, v FROM t");
    }

    private DynamicTable table(final String name) {
        return engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getDynamicTable(name);
    }

    private static List<String> rows(final DatabaseEngine from, final String sql) {
        final ResultSet rs = from.executeQuery(sql);
        final List<String> out = new ArrayList<String>();
        for (final Row row : rs.getRows()) {
            out.add(String.valueOf(row.getValues()));
        }
        return out;
    }

    /** Runs a query and answers its first cell with the chunks read and skipped, the rows evaluated and laid out. */
    private String cost(final String sql) {
        final long read = ChunkSkipping.chunksRead();
        final long skipped = ChunkSkipping.chunksSkipped();
        final long evaluated = WhereOperator.rowsEvaluated();
        final long grouped = DynamicTable.rowsGrouped();
        final Object answer = engine.executeQuery(sql).getRows().get(0).getValue(0);
        return answer + " read=" + (ChunkSkipping.chunksRead() - read) + " skipped="
            + (ChunkSkipping.chunksSkipped() - skipped) + " rows=" + (WhereOperator.rowsEvaluated() - evaluated)
            + " laidOut=" + (DynamicTable.rowsGrouped() - grouped);
    }

    /** Runs a query and answers how many rows it answered with the rows of the table that were copied for it. */
    private String copies(final String sql) {
        final long copied = RowsCopiedOnRead.rowsCopied();
        final int answered = engine.executeQuery(sql).getRows().size();
        return answered + " copied=" + (RowsCopiedOnRead.rowsCopied() - copied);
    }

    @Test
    public void aFilterOnTheKeyCopiesTheRowsOfTheChunksItReads() {
        // The rows a filter on the key reads are copied as it reads them: two chunks of ten, and the first row
        // of each of the eight others, which the filter judges the chunk by.
        assertEquals("2048 copied=2056", copies("SELECT * FROM dt WHERE k = 3"));
        assertEquals("293 copied=2056", copies("WITH c AS (SELECT * FROM dt WHERE k = 3) SELECT id FROM c WHERE v = 1"));
        assertEquals("2048 copied=2056", copies("SELECT id FROM (SELECT * FROM dt WHERE k = 3) d"));
        assertEquals("0 copied=10", copies("SELECT * FROM dt WHERE k = 77"));
        // A filter on the key that every chunk may hold rows for reads, and copies, every row.
        assertEquals("10240 copied=10240", copies("SELECT id FROM dt WHERE k <> 77"));
        // And so does one that goes on to compare a column the chunks keep no statistics of: what the statement
        // records of itself asks that column's least and greatest value of every row.
        assertEquals("293 copied=10240", copies("SELECT id FROM dt WHERE k = 3 AND v = 1"));
        // Any other read is handed its rows copied beforehand, as it always was.
        assertEquals("10240 copied=0", copies("SELECT * FROM dt"));
        assertEquals("1463 copied=0", copies("SELECT * FROM dt WHERE v = 1"));
        assertEquals("1 copied=2056", copies("SELECT COUNT(*) FROM dt WHERE k = 3"));
    }

    @Test
    public void aReadOfOneKeyValueAnswersItsRowsInTheOrderTheRefreshLeft() {
        assertEquals(rows(engine, "SELECT id, k, g, v FROM t WHERE k = 3"), rows(engine, "SELECT * FROM dt WHERE k = 3"));
        assertEquals(rows(engine, "SELECT id, k, g, v FROM t WHERE k = 3 AND v > 2 LIMIT 50"),
            rows(engine, "SELECT * FROM dt WHERE k = 3 AND v > 2 LIMIT 50"));
        assertEquals(rows(engine, "SELECT id FROM t WHERE k = 1 LIMIT 7"),
            rows(engine, "WITH c AS (SELECT * FROM dt WHERE k = 1) SELECT id FROM c LIMIT 7"));
        // Several values of the key come value by value, in the order the rows first show them.
        assertEquals("[[1, 1], [6, 1], [11, 1]]", String.valueOf(rows(engine,
            "SELECT id, k FROM (SELECT * FROM dt WHERE k IN (3, 1)) LIMIT 3")));
        assertEquals("[[10236, 1], [3, 3], [8, 3]]", String.valueOf(rows(engine,
            "SELECT id, k FROM (SELECT * FROM dt WHERE k IN (3, 1)) LIMIT 3 OFFSET 2047")));
        // A filter with a LIMIT and nothing else stops at the rows it needs: it reads the refresh's own list.
        assertEquals("[[1, 1], [3, 3], [6, 1]]", String.valueOf(rows(engine,
            "SELECT id, k FROM dt WHERE k IN (3, 1) LIMIT 3")));
    }

    @Test
    public void aReadThatIsNotFilteredOnTheKeyReadsTheRefreshsOwnList() {
        final long grouped = DynamicTable.rowsGrouped();
        assertEquals(rows(engine, "SELECT id, k, g, v FROM t"), rows(engine, "SELECT * FROM dt"));
        assertEquals(rows(engine, "SELECT id FROM t WHERE v = 3"), rows(engine, "SELECT id FROM dt WHERE v = 3"));
        assertEquals(rows(engine, "SELECT id FROM t WHERE v = 3 AND k = 2"),
            rows(engine, "SELECT id FROM dt WHERE v = 3 AND k = 2"));
        assertEquals(rows(engine, "SELECT id FROM t LIMIT 20"), rows(engine, "SELECT id FROM dt LIMIT 20"));
        assertEquals(rows(engine, "SELECT a.id FROM t a JOIN t b ON a.id = b.id WHERE a.k = 2 LIMIT 9"),
            rows(engine, "SELECT a.id FROM dt a JOIN dt b ON a.id = b.id WHERE a.k = 2 LIMIT 9"));
        assertEquals(0L, DynamicTable.rowsGrouped() - grouped, "nothing was laid out for them");
        // And goes on reading it once the grouped rows are there.
        assertEquals("2048 read=2 skipped=8 rows=2048 laidOut=1", cost("SELECT COUNT(*) FROM dt WHERE k = 3"));
        assertEquals(rows(engine, "SELECT id, k, g, v FROM t"), rows(engine, "SELECT * FROM dt"));
    }

    @Test
    public void theGroupedRowsAreThoseOfTheRefreshTheReaderReads() {
        assertEquals("2048 read=2 skipped=8 rows=2048 laidOut=1", cost("SELECT COUNT(*) FROM dt WHERE k = 3"));
        // A refresh that finds nothing new keeps the rows, and what was laid out of them.
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        assertEquals("2048 read=2 skipped=8 rows=2048 laidOut=0", cost("SELECT COUNT(*) FROM dt WHERE k = 3"));
        // Rows come, a row moves to another key, rows go: the next read on the key lays out the new refresh's rows.
        engine.execute("INSERT INTO t SELECT 20000 + SEQ4(), 3, 'g9', 1 FROM TABLE(GENERATOR(ROWCOUNT => 100))");
        engine.execute("UPDATE t SET k = 3 WHERE id = 4");
        engine.execute("DELETE FROM t WHERE id IN (3, 8)");
        assertEquals("2048 read=2 skipped=8 rows=2048 laidOut=0", cost("SELECT COUNT(*) FROM dt WHERE k = 3"));
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        assertEquals("DELTA", table("DT").getLastRefreshPath());
        assertEquals("2147 read=3 skipped=8 rows=3072 laidOut=1", cost("SELECT COUNT(*) FROM dt WHERE k = 3"));
        assertEquals(rows(engine, "SELECT id, k, g, v FROM t WHERE k = 3"), rows(engine, "SELECT * FROM dt WHERE k = 3"));
        assertEquals(rows(engine, "SELECT id, k, g, v FROM t"), rows(engine, "SELECT * FROM dt"));
        // A read at a point reads the list of the refresh that stood then, as it was left.
        assertEquals("2147 read=0 skipped=0 rows=10338 laidOut=0",
            cost("SELECT COUNT(*) FROM dt AT(OFFSET => 0) WHERE k = 3"));
    }

    @Test
    public void theTableKeepsTheGroupedRowsOfItsLastRefreshAndHandsOutNoOther() {
        final DynamicTable dt = table("DT");
        final int key = 1;
        final DynamicTableRefresh first = dt.lastRefresh();
        assertNull(dt.groupedRows(first, key, false), "a reader that may not lay them out is given none");
        final GroupedRows laidOut = dt.groupedRows(first, key, true);
        assertNotNull(laidOut);
        assertSame(laidOut, dt.groupedRows(first, key, false), "kept for the readers after");
        assertEquals(ROWS, laidOut.size());
        assertEquals("[0, 0, g0, 0]", String.valueOf(laidOut.rowAt(0)));
        assertEquals("[5, 0, g1, 5]", String.valueOf(laidOut.rowAt(1)));
        assertEquals("[1, 1, g0, 1]", String.valueOf(laidOut.rowAt(2048)));
        assertSame(first.rowAt(1), laidOut.rowAt(2048), "the refresh's own rows, none copied");
        assertNull(dt.groupedRows(first, 2, false), "rows grouped by another column are not these");

        engine.execute("INSERT INTO t VALUES (90000, 2, 'g0', 0)");
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        final DynamicTableRefresh second = dt.lastRefresh();
        assertNull(dt.groupedRows(second, key, false), "the rows of the refresh before are not the new refresh's");
        assertSame(laidOut, dt.groupedRows(first, key, true), "a reader of the refresh before reads its own rows");
        final GroupedRows next = dt.groupedRows(second, key, true);
        assertEquals(ROWS + 1, next.size());
        assertSame(next, dt.groupedRows(second, key, false));
        assertNull(dt.groupedRows(first, key, true),
            "one refresh's rows are kept, the last one's: a reader of an earlier one lays nothing out");
        assertSame(next, dt.groupedRows(second, key, false), "and what the last one's readers read stands");
    }

    @Test
    public void aKeyOfTwoColumnsGroupsByItsFirstColumn() {
        engine.execute("CREATE DYNAMIC TABLE two" + OPTIONS + " CLUSTER BY (k, g) AS SELECT id, k, g, v FROM t");
        // The rows of k = 3 stand in two chunks, in the refresh's order: each holds every value of g.
        assertEquals("512 read=2 skipped=8 rows=2048 laidOut=1",
            cost("SELECT COUNT(*) FROM two WHERE k = 3 AND g = 'g1'"));
        assertEquals("2048 read=2 skipped=8 rows=2048 laidOut=0", cost("SELECT COUNT(*) FROM two WHERE k = 3"));
        assertEquals(rows(engine, "SELECT id FROM t WHERE k = 3"), rows(engine, "SELECT id FROM two WHERE k = 3"));
        assertEquals(rows(engine, "SELECT id FROM t WHERE k = 3 AND g = 'g1'"),
            rows(engine, "SELECT id FROM two WHERE k = 3 AND g = 'g1'"));
        // A filter on the second column alone reads the refresh's own list, whose chunks hold every value.
        assertEquals("2560 read=10 skipped=0 rows=10240 laidOut=0", cost("SELECT COUNT(*) FROM two WHERE g = 'g1'"));
    }

    @Test
    public void aKeyThatHoldsAValueForEveryRowLeavesTheRowsAsTheyStand() {
        engine.execute("CREATE DYNAMIC TABLE byid" + OPTIONS + " CLUSTER BY (id) AS SELECT id, k, g, v FROM t");
        // The rows stand in the order of id as the refresh left them: a chunk's bounds tell where an id lies.
        assertEquals("1 read=1 skipped=9 rows=1024 laidOut=1", cost("SELECT COUNT(*) FROM byid WHERE id = 5000"));
        assertEquals("100 read=1 skipped=9 rows=1024 laidOut=0",
            cost("SELECT COUNT(*) FROM byid WHERE id >= 100 AND id < 200"));
        final DynamicTable byId = table("BYID");
        assertSame(byId.lastRefresh().rowAt(77), byId.groupedRows(byId.lastRefresh(), 0, false).rowAt(77));
        assertEquals(rows(engine, "SELECT id FROM t WHERE id > 10000"), rows(engine, "SELECT id FROM byid WHERE id > 10000"));
    }

    @Test
    public void aDynamicTableThatReadsAnotherReadsItInTheOrderItsRefreshLeft() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DYNAMIC_TABLES_VERIFY_DELTA, "true");
        final DatabaseEngine verified = new DatabaseEngine(config);
        try {
            verified.execute("CREATE DATABASE d");
            verified.execute("USE d.PUBLIC");
            verified.execute("CREATE WAREHOUSE IF NOT EXISTS cw");
            verified.execute("CREATE TABLE t (id INT, k INT, v INT)");
            verified.execute("INSERT INTO t SELECT SEQ4(), SEQ4() % 5, SEQ4() % 7 FROM TABLE(GENERATOR(ROWCOUNT => 6000))");
            verified.execute("CREATE DYNAMIC TABLE up" + OPTIONS + " CLUSTER BY (k) AS SELECT id, k, v FROM t");
            assertEquals("[1200]", String.valueOf(rows(verified, "SELECT COUNT(*) FROM up WHERE k = 2").get(0)));
            verified.execute("CREATE DYNAMIC TABLE down" + OPTIONS + " CLUSTER BY (k)"
                + " AS SELECT id, k, v * 2 AS twice FROM up WHERE k IN (1, 3)");
            // The table below holds its rows in the order of the table above's refresh, not grouped.
            assertEquals("[[1, 1, 2], [3, 3, 6], [6, 1, 12], [8, 3, 2]]",
                String.valueOf(rows(verified, "SELECT * FROM down LIMIT 4")));
            for (int round = 0; round < 4; round++) {
                verified.execute("INSERT INTO t SELECT " + (7000 + round * 100) + " + SEQ4(), SEQ4() % 5, 1"
                    + " FROM TABLE(GENERATOR(ROWCOUNT => 40))");
                verified.execute("UPDATE t SET k = (k + 1) % 5 WHERE id % 211 = " + round);
                verified.execute("DELETE FROM t WHERE id % 307 = " + round);
                // Each refresh by change is checked against the table's whole query, row for row and in order.
                verified.execute("ALTER DYNAMIC TABLE down REFRESH");
                assertEquals(rows(verified, "SELECT id, k, v * 2 FROM t WHERE k IN (1, 3)"),
                    rows(verified, "SELECT * FROM down"));
                assertEquals(rows(verified, "SELECT id, k, v * 2 FROM t WHERE k = 3"),
                    rows(verified, "SELECT * FROM down WHERE k = 3"));
                assertEquals(rows(verified, "SELECT id, k, v FROM t WHERE k = 2"),
                    rows(verified, "SELECT * FROM up WHERE k = 2"));
            }
            assertEquals("DELTA", verified.getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable("DOWN")
                .getLastRefreshPath());
        } finally {
            verified.shutdown();
        }
    }

    @Test
    public void switchedOffNothingIsLaidOutAndEveryRowIsEvaluated() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_STORAGE_CLUSTERING, "false");
        final DatabaseEngine plain = new DatabaseEngine(config);
        try {
            plain.execute("CREATE DATABASE d");
            plain.execute("USE d.PUBLIC");
            plain.execute("CREATE WAREHOUSE IF NOT EXISTS cw");
            plain.execute("CREATE TABLE t (id INT, k INT)");
            plain.execute("INSERT INTO t SELECT SEQ4(), SEQ4() % 5 FROM TABLE(GENERATOR(ROWCOUNT => 5000))");
            plain.execute("CREATE DYNAMIC TABLE dt" + OPTIONS + " CLUSTER BY (k) AS SELECT id, k FROM t");
            final long grouped = DynamicTable.rowsGrouped();
            assertEquals("[[3, 3], [8, 3]]", String.valueOf(rows(plain, "SELECT * FROM dt WHERE k = 3 LIMIT 2")));
            assertEquals("[[1, 1], [3, 3], [6, 1]]",
                String.valueOf(rows(plain, "SELECT * FROM dt WHERE k IN (1, 3) LIMIT 3")));
            final long evaluated = WhereOperator.rowsEvaluated();
            assertEquals(1000L, ((Number) plain.executeQuery("SELECT COUNT(*) FROM dt WHERE k = 3").getRows().get(0)
                .getValue(0)).longValue());
            assertEquals(5000L, WhereOperator.rowsEvaluated() - evaluated);
            assertEquals(0L, DynamicTable.rowsGrouped() - grouped);
        } finally {
            plain.shutdown();
        }
    }

    /** An engine sessions share, holding a dynamic table of 5,120 rows whose key takes five values in turn. */
    private static ConcurrentDatabaseEngine sharedEngine(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final ConcurrentDatabaseEngine shared = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        final SessionContext session = shared.createSession();
        shared.execute("CREATE DATABASE d", session);
        shared.execute("USE d.PUBLIC", session);
        shared.execute("CREATE WAREHOUSE IF NOT EXISTS cw", session);
        shared.execute("CREATE TABLE t (id INT, k INT)", session);
        shared.execute("CREATE TABLE sink (id INT)", session);
        shared.execute("INSERT INTO t SELECT SEQ4(), SEQ4() % 5 FROM TABLE(GENERATOR(ROWCOUNT => 5120))", session);
        shared.execute("CREATE DYNAMIC TABLE dt" + OPTIONS + " CLUSTER BY (k) AS SELECT id, k FROM t", session);
        return shared;
    }

    @Test
    public void aStatementThatHoldsTheEngineAloneLaysNothingOutAndTheNextQueryDoes() {
        final ConcurrentDatabaseEngine shared = sharedEngine(false);
        try {
            final SessionContext session = shared.createSession();
            shared.execute("USE d.PUBLIC", session);
            final long grouped = DynamicTable.rowsGrouped();
            // A statement that writes holds the engine alone here: it reads the refresh's own list.
            shared.execute("INSERT INTO sink SELECT id FROM dt WHERE k = 3", session);
            assertEquals(0L, DynamicTable.rowsGrouped() - grouped);
            assertEquals("[1024, 3, 5118]", String.valueOf(shared.executeQuery(
                "SELECT COUNT(*), MIN(id), MAX(id) FROM sink", session).getRows().get(0).getValues()));
            // A query shares the engine: the first one on the key lays the rows out.
            assertEquals("[1024]", String.valueOf(shared.executeQuery(
                "SELECT COUNT(*) FROM dt WHERE k = 3", session).getRows().get(0).getValues()));
            assertEquals(1L, DynamicTable.rowsGrouped() - grouped);
            shared.execute("INSERT INTO sink SELECT id FROM dt WHERE k = 4", session);
            assertEquals(1L, DynamicTable.rowsGrouped() - grouped);
            assertEquals("[2048]", String.valueOf(shared.executeQuery(
                "SELECT COUNT(*) FROM sink", session).getRows().get(0).getValues()));
        } finally {
            shared.shutdown();
        }
    }

    @Test
    public void whereStatementsComputeBesideEachOtherAStatementThatWritesLaysTheRowsOutToo() {
        final ConcurrentDatabaseEngine shared = sharedEngine(true);
        try {
            final SessionContext session = shared.createSession();
            shared.execute("USE d.PUBLIC", session);
            final long grouped = DynamicTable.rowsGrouped();
            // It computes sharing the engine, as a query does, and takes the data only to store its rows.
            shared.execute("INSERT INTO sink SELECT id FROM dt WHERE k = 3", session);
            assertEquals(1L, DynamicTable.rowsGrouped() - grouped);
            assertEquals("[1024, 3, 5118]", String.valueOf(shared.executeQuery(
                "SELECT COUNT(*), MIN(id), MAX(id) FROM sink", session).getRows().get(0).getValues()));
        } finally {
            shared.shutdown();
        }
    }
}
