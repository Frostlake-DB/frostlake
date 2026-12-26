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
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A filter on a clustering key answers the same rows in the same order whether the scan skips chunks by their
 * statistics or reads every row: two engines, one with clustering keys switched off, are given the same statements
 * and every answer - rows with their values' kinds, their order, or the refusal's words - is held against the
 * other's.
 *
 * <p>The tables are generated from a seed, one for each kind of key: text, text under a collation, whole and scaled
 * numbers, FLOAT, DATE, TIMESTAMP, BOOLEAN and a VARIANT of mixed kinds. Their rows come in stretches of one key
 * value, long and short, with NULLs and repeated values, so a chunk may hold one value, a range or a mix. The
 * filters are generated too: every comparison, IN and BETWEEN with their negations, the literal on either side,
 * literals that are stored, are not, or are of another kind, alone and beside conjuncts that fault for some rows -
 * read in a plain select, through a common table expression, a derived table and an aliased relation; then again
 * after rows were written, moved to another key, deleted and truncated, inside a transaction that sees its own
 * rows, after one rolled back, through a stream and at a past point.
 */
public class ChunkSkippingEquivalenceTest {

    private static final int ROWS = 3_200;

    private static final String[] KINDS = {"TEXT", "CI", "WHOLE", "SCALED", "FLOAT", "DATE", "TS", "BOOL", "DOC"};
    private static final String[] TYPES = {"VARCHAR", "VARCHAR COLLATE 'en-ci'", "NUMBER(10,0)", "NUMBER(10,2)",
        "FLOAT", "DATE", "TIMESTAMP_NTZ", "BOOLEAN", "VARIANT"};
    /** How a key's text, as a row is written, becomes the column's value. */
    private static final String[] READS = {"c.$2", "c.$2", "c.$2::NUMBER(10,0)", "c.$2::NUMBER(10,2)", "c.$2::FLOAT",
        "c.$2::DATE", "c.$2::TIMESTAMP_NTZ", "c.$2::BOOLEAN", "PARSE_JSON(c.$2)"};
    /** The values a key takes, as the texts rows are written from. */
    private static final String[][] STORED = {
        {"", "A", "a", "aa", "ab", "b", "B", "k1", "k10", "k2", "Z", "10", "9", "\uFF71", "\uD83D\uDE00"},
        {"", "A", "a", "aa", "ab", "b", "B", "k1", "k10", "k2", "Z", "10", "9"},
        {"-5", "0", "1", "2", "3", "10", "99", "100", "1000000"},
        {"-1.50", "0.00", "0.01", "1.00", "1.10", "2.50", "99.99"},
        {"-1.5", "0", "0.5", "1", "2.25", "1e10", "NaN", "inf"},
        {"2024-01-01", "2024-01-02", "2024-02-29", "2025-12-31"},
        {"2024-01-01 00:00:00", "2024-01-01 12:30:00.123", "2025-06-01 08:00:00"},
        {"true", "false"},
        {"1", "2.5", "\"a\"", "\"b\"", "true", "{\"x\":1}", "[1,2]", "10"}};
    /** The literals a filter compares a key with: stored values, values between and beside them, other kinds. */
    private static final String[][] LITERALS = {
        {"''", "'A'", "'a'", "'aa'", "'b'", "'k1'", "'k10'", "'Z'", "'zz'", "'10'", "'0'", "5", "NULL",
            "'\uFF71'", "'\uD83D\uDE00'"},
        {"''", "'A'", "'a'", "'AA'", "'b'", "'K1'", "'k10'", "'z'", "'zz'", "'10'", "NULL"},
        {"-5", "0", "1", "2", "4", "10", "100", "1000000", "2000000", "1.5", "'3'", "'x'", "NULL"},
        {"-1.50", "0", "0.01", "1", "1.10", "2.5", "99.99", "100", "'1.1'", "NULL"},
        {"-1.5", "0", "0.5", "1", "2.25", "1e10", "'NaN'::FLOAT", "'inf'::FLOAT", "3", "NULL"},
        {"'2024-01-01'", "'2024-01-02'::DATE", "'2024-02-29'", "'2025-12-31'::DATE", "'2023-06-01'::DATE", "'2024-01-03'::DATE - 1",
            "NULL"},
        {"'2024-01-01 00:00:00'", "'2024-01-01 12:30:00.123'::TIMESTAMP_NTZ", "'2025-06-01 08:00:00'",
            "'2024-06-01'::TIMESTAMP_NTZ", "'2024-01-02 00:30:00.123'::TIMESTAMP_NTZ - INTERVAL '12 HOUR'", "NULL"},
        {"TRUE", "FALSE", "'true'", "NULL"},
        {"1", "2.5", "'a'", "'b'", "TRUE", "10", "NULL"}};

    private ConcurrentDatabaseEngine skipping;
    private ConcurrentDatabaseEngine reading;
    private SessionContext skippingSession;
    private SessionContext readingSession;
    private int compared;
    private int refused;

    private static ConcurrentDatabaseEngine engine(final boolean parallelWrites, final boolean clustering) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_STORAGE_CLUSTERING, String.valueOf(clustering));
        return new ConcurrentDatabaseEngine(new EngineConfig(properties));
    }

    @AfterEach
    public void tearDown() {
        if (skipping != null) {
            skipping.shutdown();
            skipping = null;
        }
        if (reading != null) {
            reading.shutdown();
            reading = null;
        }
    }

    private static String answer(final ConcurrentDatabaseEngine engine, final SessionContext session,
                                 final String sql) {
        final ResultSet rows;
        try {
            rows = engine.executeQuery(sql, session);
        } catch (final RuntimeException refusal) {
            return "REFUSED " + refusal.getMessage();
        }
        final StringBuilder out = new StringBuilder();
        for (final Row row : rows.getRows()) {
            for (final Object value : row.getValues()) {
                out.append(value == null ? "NULL" : value.getClass().getSimpleName() + ":" + value).append('|');
            }
            out.append('\n');
        }
        return out.toString();
    }

    /** Runs a statement on both engines and holds their answers against each other. */
    private String both(final String sql) {
        final String answered = answer(skipping, skippingSession, sql);
        assertEquals(answer(reading, readingSession, sql), answered, sql);
        compared++;
        if (answered.startsWith("REFUSED")) {
            refused++;
        }
        return answered;
    }

    /** Runs a statement that writes on both engines: it succeeds on both, or is refused in the same words. */
    private void write(final String sql) {
        String refusal = null;
        try {
            skipping.execute(sql, skippingSession);
        } catch (final RuntimeException refused) {
            refusal = String.valueOf(refused.getMessage());
        }
        String other = null;
        try {
            reading.execute(sql, readingSession);
        } catch (final RuntimeException refused) {
            other = String.valueOf(refused.getMessage());
        }
        assertEquals(other, refusal, sql);
    }

    private static String quoted(final String text) {
        return text == null ? "NULL" : "'" + text.replace("'", "''") + "'";
    }

    /** Fills a kind's table: stretches of one key value, long and short, a NULL now and then. */
    private void fill(final int kind, final Random random, final int from, final int rows) {
        final String[] stored = STORED[kind];
        int id = from;
        String key = null;
        int left = 0;
        while (id < from + rows) {
            final StringBuilder sql = new StringBuilder("INSERT INTO T_" + KINDS[kind] + " SELECT c.$1, "
                + READS[kind] + ", c.$3, c.$4 FROM (VALUES ");
            for (int i = 0; i < 300 && id < from + rows; i++, id++) {
                if (left == 0) {
                    final int shape = random.nextInt(10);
                    left = shape < 3 ? 1 : shape < 6 ? 1 + random.nextInt(40) : 300 + random.nextInt(1500);
                    key = random.nextInt(12) == 0 ? null : stored[random.nextInt(stored.length)];
                }
                left--;
                sql.append(i == 0 ? "" : ", ").append('(').append(id).append(", ").append(quoted(key)).append(", ")
                    .append(id % 4).append(", ").append(quoted("s" + id % 9)).append(')');
            }
            write(sql.append(") c").toString());
        }
    }

    /** The filters over a key, the key written as {@code @K}. */
    private static List<String> filters(final int kind, final Random random) {
        final String[] literals = LITERALS[kind];
        final List<String> filters = new ArrayList<String>();
        final String[] comparisons = {"=", "<>", "<", "<=", ">", ">="};
        for (final String literal : literals) {
            for (final String comparison : comparisons) {
                filters.add("@K " + comparison + " " + literal);
            }
            filters.add(literal + " = @K");
            filters.add(literal + " < @K");
            filters.add(literal + " >= @K");
        }
        for (int i = 0; i < 10; i++) {
            final String one = literals[random.nextInt(literals.length)];
            final String two = literals[random.nextInt(literals.length)];
            filters.add("@K IN (" + one + ", " + two + ")");
            filters.add("@K NOT IN (" + one + ", " + two + ")");
            filters.add("@K BETWEEN " + one + " AND " + two);
            filters.add("@K NOT BETWEEN " + one + " AND " + two);
            filters.add("@K > " + one + " AND @K <= " + two);
            filters.add("@K = " + one + " AND g = 1");
            filters.add("g = 1 AND @K = " + one);
            filters.add("@K = " + one + " AND 12 / (g - 1) > 2");
            filters.add("12 / (g - 1) > 2 AND @K = " + one);
            filters.add("@K >= " + one + " AND TO_NUMBER(s) = 1");
            filters.add("@K = " + one + " OR g = 0 AND id < 40");
            filters.add("NOT (@K = " + one + ")");
            filters.add("@K = " + one + " AND s LIKE 's1%' AND @K <> " + two);
            filters.add("@K = " + one + " AND SEQ4() < 5000");
            filters.add("g = 1 AND id >= 40 AND s IS NOT NULL AND @K >= " + one);
            filters.add("s <> 's1' AND @K < " + one + " AND 12 / (g - 1) > 2");
            filters.add("id > 100 AND 12 / (g - 1) > 2 AND @K = " + one);
            filters.add("g = 'x' AND @K = " + one);
        }
        filters.add("@K IS NULL");
        filters.add("@K IS NOT NULL AND g = 3");
        return filters;
    }

    /** Asks a kind's table every filter, in one shape of query or another. */
    private void ask(final int kind, final List<String> filters, final int every) {
        final String table = "T_" + KINDS[kind];
        for (int i = 0; i < filters.size(); i += every) {
            final String filter = filters.get(i).replace("@K", "k");
            both("SELECT * FROM " + table + " WHERE " + filter);
            switch (i % 4) {
                case 0:
                    both("WITH c AS (SELECT * FROM " + table + " WHERE " + filter
                        + ") SELECT id, k FROM c WHERE g <> 2");
                    break;
                case 1:
                    both("SELECT COUNT(*), MIN(x.id), MAX(x.id) FROM " + table + " x WHERE "
                        + filters.get(i).replace("@K", "x.k"));
                    break;
                case 2:
                    both("SELECT d.id FROM (SELECT * FROM " + table + " WHERE " + filter
                        + ") d ORDER BY d.id DESC LIMIT 7");
                    break;
                default:
                    both("SELECT id, k FROM " + table + " WHERE " + filter + " LIMIT 9");
                    break;
            }
        }
    }

    /**
     * @param parallelWrites whether the engines apply statements beside each other
     * @param seed           what the rows and the filters are drawn from
     * @param every          one kind of key in this many is run
     */
    private void run(final boolean parallelWrites, final long seed, final int every) {
        skipping = engine(parallelWrites, true);
        reading = engine(parallelWrites, false);
        skippingSession = skipping.createSession();
        readingSession = reading.createSession();
        write("CREATE DATABASE d");
        write("USE d.PUBLIC");
        final Random random = new Random(seed);
        final long skippedBefore = ChunkSkipping.chunksSkipped();
        for (int kind = 0; kind < KINDS.length; kind += every) {
            final String table = "T_" + KINDS[kind];
            write("CREATE TABLE " + table + " (id INT, k " + TYPES[kind] + ", g INT, s VARCHAR) CLUSTER BY (k)");
            write("CREATE STREAM S_" + KINDS[kind] + " ON TABLE " + table);
            fill(kind, random, 0, ROWS);
            final List<String> filters = filters(kind, random);
            ask(kind, filters, 1);
            final String[] literals = LITERALS[kind];
            final String moved = literals[random.nextInt(4)];

            // Rows written after the chunks were taken, a row moved to another key, rows deleted.
            fill(kind, random, ROWS, 700);
            ask(kind, filters, 5);
            write("UPDATE " + table + " SET k = " + moved + " WHERE id % 97 = 3");
            both("SELECT id, k FROM " + table + " BEFORE(STATEMENT => LAST_QUERY_ID()) WHERE k = " + moved);
            ask(kind, filters, 5);
            write("DELETE FROM " + table + " WHERE id % 53 = 7 OR id BETWEEN 1100 AND 1180");
            both("SELECT id, k FROM " + table + " BEFORE(STATEMENT => LAST_QUERY_ID()) WHERE k <> " + moved);
            ask(kind, filters, 5);
            both("SELECT id, k, METADATA$ACTION, METADATA$ISUPDATE FROM S_" + KINDS[kind] + " WHERE k = " + moved);
            both("SELECT id, k FROM " + table + " AT(OFFSET => 0) WHERE k >= " + moved);

            // Inside a transaction, which sees its own rows; then rolled back; then one that commits.
            write("BEGIN");
            fill(kind, random, ROWS + 700, 60);
            write("UPDATE " + table + " SET k = " + moved + " WHERE id % 89 = 5");
            write("DELETE FROM " + table + " WHERE id % 71 = 9");
            ask(kind, filters, 9);
            write("ROLLBACK");
            ask(kind, filters, 9);
            write("BEGIN");
            write("DELETE FROM " + table + " WHERE id % 61 = 2");
            fill(kind, random, ROWS + 800, 40);
            write("COMMIT");
            ask(kind, filters, 9);

            write("TRUNCATE TABLE " + table);
            ask(kind, filters, 17);
            fill(kind, random, 9_000, 1_500);
            ask(kind, filters, 7);
        }
        final int kinds = (KINDS.length + every - 1) / every;
        assertTrue(compared > 250 * kinds, "answers compared: " + compared);
        assertTrue(refused > 0 && refused < compared / 2, "refusals compared: " + refused + " of " + compared);
        assertTrue(ChunkSkipping.chunksSkipped() - skippedBefore > 100 * kinds,
            "chunks skipped: " + (ChunkSkipping.chunksSkipped() - skippedBefore));
    }

    @Test
    public void everyFilterAnswersTheSameWithChunksSkippedAndWithout() {
        run(false, 1L, 1);
    }

    @Test
    public void theSameWhereStatementsApplyBesideEachOther() {
        run(true, 2L, 2);
    }
}
