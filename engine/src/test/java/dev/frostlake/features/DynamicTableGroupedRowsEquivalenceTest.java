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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dynamic tables with clustering keys answer the same in an engine that lays their rows out grouped and skips chunks
 * and in one with clustering keys switched off: two engines are given the same statements - rows written to the
 * tables' input in an order that mixes the keys, moved to another key, deleted, the tables refreshed by the change
 * of their input and by their whole query, every refresh by change checked against the whole query
 * ({@code dynamicTables.verifyDelta}) - and after each round every table is read on both.
 *
 * <p>What must be the same: a read that is not filtered on the key, row for row and in order; a read of one key
 * value, row for row and in order; a read on the key that spans several values, row for row once both answers are
 * put in one order (the engine that groups answers them value by value); a stream on a table, a read at a past
 * point, and the table below another table.
 */
public class DynamicTableGroupedRowsEquivalenceTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = w REFRESH_MODE = INCREMENTAL";
    private static final String[] KEYS = {"'a'", "'b'", "'c'", "'d'", "'e'", "NULL"};

    private ConcurrentDatabaseEngine grouping;
    private ConcurrentDatabaseEngine plain;
    private SessionContext groupingSession;
    private SessionContext plainSession;
    private int nextId;

    private static ConcurrentDatabaseEngine engine(final boolean parallelWrites, final boolean clustering) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_STORAGE_CLUSTERING, String.valueOf(clustering));
        properties.setProperty(EngineConfig.PROP_DYNAMIC_TABLES_VERIFY_DELTA, "true");
        return new ConcurrentDatabaseEngine(new EngineConfig(properties));
    }

    @AfterEach
    public void tearDown() {
        if (grouping != null) {
            grouping.shutdown();
            grouping = null;
        }
        if (plain != null) {
            plain.shutdown();
            plain = null;
        }
    }

    private static List<String> answer(final ConcurrentDatabaseEngine engine, final SessionContext session,
                                       final String sql) {
        final List<String> out = new ArrayList<String>();
        final ResultSet rows;
        try {
            rows = engine.executeQuery(sql, session);
        } catch (final RuntimeException refusal) {
            out.add("REFUSED " + refusal.getMessage());
            return out;
        }
        for (final Row row : rows.getRows()) {
            final StringBuilder line = new StringBuilder();
            for (final Object value : row.getValues()) {
                line.append(value == null ? "NULL" : value.getClass().getSimpleName() + ":" + value).append('|');
            }
            out.add(line.toString());
        }
        return out;
    }

    /** Both engines answer the same rows in the same order. */
    private void same(final String sql) {
        assertEquals(answer(plain, plainSession, sql), answer(grouping, groupingSession, sql), sql);
    }

    /** Both engines answer the same rows, in whatever order each. */
    private void sameRows(final String sql) {
        final List<String> expected = answer(plain, plainSession, sql);
        final List<String> answered = answer(grouping, groupingSession, sql);
        Collections.sort(expected);
        Collections.sort(answered);
        assertEquals(expected, answered, sql);
    }

    private void write(final String sql) {
        grouping.execute(sql, groupingSession);
        plain.execute(sql, plainSession);
    }

    private void insert(final Random random, final int rows) {
        final StringBuilder sql = new StringBuilder("INSERT INTO raw SELECT c.$1, c.$2, c.$3, c.$4, c.$5 FROM (VALUES ");
        for (int i = 0; i < rows; i++) {
            final int id = nextId++;
            sql.append(i == 0 ? "" : ", ").append('(').append(id).append(", ").append(KEYS[random.nextInt(KEYS.length)])
                .append(", ").append(random.nextInt(4)).append(", ").append(id % 50).append(", ")
                .append(random.nextInt(9)).append(')');
        }
        write(sql.append(") c").toString());
    }

    private void readEverything(final Random random) {
        final String[] tables = {"plain_rows", "latest", "below", "two_keys"};
        for (final String table : tables) {
            same("SELECT * FROM " + table);
            same("SELECT * FROM " + table + " WHERE v > 3");
            same("SELECT * FROM " + table + " WHERE v > 3 AND k = 'b'");
            same("SELECT COUNT(*), SUM(v) FROM " + table);
            for (final String key : KEYS) {
                same("SELECT * FROM " + table + " WHERE k = " + key);
                same("SELECT * FROM " + table + " WHERE k = " + key + " AND v <> 2 LIMIT 15");
                same("WITH c AS (SELECT * FROM " + table + " WHERE k = " + key + ") SELECT id, v FROM c WHERE v < 6");
                same("SELECT COUNT(*), MIN(id), MAX(id) FROM " + table + " x WHERE x.k = " + key);
            }
            sameRows("SELECT * FROM " + table + " WHERE k IN ('a', 'd')");
            sameRows("SELECT * FROM " + table + " WHERE k >= 'c'");
            sameRows("SELECT * FROM " + table + " WHERE k <> 'a' AND v = 1");
            sameRows("SELECT * FROM " + table + " WHERE k BETWEEN 'b' AND 'd' AND 8 / (v - 4) > 0");
            same("SELECT id FROM " + table + " WHERE k > 'a' ORDER BY id DESC LIMIT 12");
            same("SELECT k, COUNT(*) FROM " + table + " WHERE k < 'e' GROUP BY k ORDER BY k");
            same("SELECT * FROM " + table + " WHERE k IS NULL");
        }
        final int g = random.nextInt(4);
        same("SELECT * FROM two_keys WHERE k = 'c' AND g = " + g);
        same("SELECT * FROM two_keys WHERE g = " + g);
        sameRows("SELECT * FROM two_keys WHERE k IN ('a', 'e') AND g = " + g);
        same("SELECT a.id, b.v FROM plain_rows a JOIN latest b ON a.id = b.id WHERE a.k = 'b' ORDER BY a.id LIMIT 20");
    }

    private void run(final boolean parallelWrites, final long seed) {
        grouping = engine(parallelWrites, true);
        plain = engine(parallelWrites, false);
        groupingSession = grouping.createSession();
        plainSession = plain.createSession();
        write("CREATE DATABASE d");
        write("USE d.PUBLIC");
        write("CREATE WAREHOUSE w");
        write("CREATE TABLE raw (id INT, k VARCHAR, g INT, slot INT, v INT)");
        final Random random = new Random(seed);
        nextId = 1;
        final long skippedBefore = ChunkSkipping.chunksSkipped();
        final long groupedBefore = DynamicTable.rowsGrouped();
        for (int i = 0; i < 9; i++) {
            insert(random, 400);
        }
        write("CREATE DYNAMIC TABLE plain_rows" + OPTIONS + " CLUSTER BY (k) AS SELECT id, k, g, v FROM raw WHERE v <> 8");
        write("CREATE DYNAMIC TABLE latest" + OPTIONS + " CLUSTER BY (k) AS SELECT id, k, g, v FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY slot, g ORDER BY id DESC)");
        write("CREATE DYNAMIC TABLE below" + OPTIONS + " CLUSTER BY (k) AS SELECT id, k, g, v + 1 AS v FROM plain_rows"
            + " WHERE k IN ('c', 'a', 'b')");
        write("CREATE DYNAMIC TABLE two_keys" + OPTIONS + " CLUSTER BY (k, g) AS SELECT id, k, g, v FROM raw");
        write("CREATE STREAM changes ON DYNAMIC TABLE plain_rows");
        readEverything(random);
        for (int round = 0; round < 6; round++) {
            insert(random, 30 + random.nextInt(300));
            write("UPDATE raw SET k = " + KEYS[random.nextInt(KEYS.length)] + ", v = " + random.nextInt(9)
                + " WHERE id % " + (17 + random.nextInt(9)) + " = " + random.nextInt(5));
            write("DELETE FROM raw WHERE id % " + (23 + random.nextInt(9)) + " = " + random.nextInt(7));
            if (round == 3) {
                // Read on the key between the write and the refresh: the tables hold what their refresh left.
                readEverything(random);
            }
            write("ALTER DYNAMIC TABLE below REFRESH");
            write("ALTER DYNAMIC TABLE latest REFRESH");
            write("ALTER DYNAMIC TABLE two_keys REFRESH");
            readEverything(random);
            sameRows("SELECT id, k, v, METADATA$ACTION FROM changes WHERE k = 'a'");
            same("SELECT COUNT(*) FROM plain_rows BEFORE(STATEMENT => LAST_QUERY_ID(-1)) WHERE k = 'b'");
            if (round == 4) {
                write("ALTER DYNAMIC TABLE latest REFRESH");
                write("TRUNCATE TABLE raw");
                insert(random, 700);
                write("ALTER DYNAMIC TABLE below REFRESH");
                write("ALTER DYNAMIC TABLE latest REFRESH");
                write("ALTER DYNAMIC TABLE two_keys REFRESH");
                readEverything(random);
            }
        }
        assertTrue(ChunkSkipping.chunksSkipped() - skippedBefore > 200,
            "chunks skipped: " + (ChunkSkipping.chunksSkipped() - skippedBefore));
        assertTrue(DynamicTable.rowsGrouped() - groupedBefore > 20,
            "refreshes laid out grouped: " + (DynamicTable.rowsGrouped() - groupedBefore));
    }

    @Test
    public void everyReadAnswersTheSameWithTheRowsGroupedAndWithout() {
        run(false, 11L);
    }

    @Test
    public void theSameWhereStatementsApplyBesideEachOther() {
        run(true, 12L);
    }
}
