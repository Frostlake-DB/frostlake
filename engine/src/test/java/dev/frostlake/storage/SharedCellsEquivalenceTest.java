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
import dev.frostlake.metastore.model.DynamicTable;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two engines, one storing rows through the shared values of their columns and one storing them as they are
 * written, are given the same statements over tables of every column type with NULLs: every answer is held
 * against the other's - rows, value classes, order, or the refusal's words - through scans, filters, joins,
 * grouping, ordering, UPDATE, DELETE and MERGE, transactions rolled back and committed, streams, reads at a past
 * point, clones, columns added and dropped, and dynamic tables refreshed by the change of their input.
 */
public class SharedCellsEquivalenceTest {

    private static final String[] COLUMNS = {"n", "d", "f", "s", "ci", "b", "dt", "tm", "ts", "tz", "lz", "bin", "v",
        "o", "a"};
    private static final String[] TYPES = {"NUMBER(10,0)", "NUMBER(10,2)", "FLOAT", "VARCHAR",
        "VARCHAR COLLATE 'en-ci'", "BOOLEAN", "DATE", "TIME", "TIMESTAMP_NTZ", "TIMESTAMP_TZ", "TIMESTAMP_LTZ",
        "BINARY", "VARIANT", "OBJECT", "ARRAY"};
    /** How a cell's text, as a row is written, becomes the column's value; the text is {@code c.$i}. */
    private static final String[] READS = {"@::NUMBER(10,0)", "@::NUMBER(10,2)", "@::FLOAT", "@", "@", "@::BOOLEAN",
        "@::DATE", "@::TIME", "@::TIMESTAMP_NTZ", "@::TIMESTAMP_TZ", "@::TIMESTAMP_LTZ", "TO_BINARY(@, 'HEX')",
        "PARSE_JSON(@)", "PARSE_JSON(@)::OBJECT", "PARSE_JSON(@)::ARRAY"};
    private static final String LONG_TEXT = "a text that is longer than the longest text a column shares, twice ";
    /** The values a column takes, as the texts rows are written from: few, so that they repeat. */
    private static final String[][] STORED = {
        {"0", "1", "127", "128", "1000", "-5", "99999"},
        {"0.00", "1.10", "1.1", "99.99", "-1.50"},
        {"0", "-0", "0.5", "NaN", "inf", "1e10"},
        {"", "a", "A", "a ", "ACTIVE", "INACTIVE", LONG_TEXT + "x", LONG_TEXT + "y"},
        {"a", "A", "b"},
        {"true", "false"},
        {"2024-01-01", "2024-02-29", "2025-12-31"},
        {"00:00:00", "12:30:00.123", "23:59:59"},
        {"2024-01-01 00:00:00", "2024-01-01 12:30:00.123", "2025-06-01 08:00:00"},
        {"2024-01-01 00:00:00 +01:00", "2023-12-31 23:00:00 +00:00", "2024-01-01 00:00:00 +0100",
            "2025-06-01 08:00:00 -05:00"},
        {"2024-01-01 00:00:00", "2024-01-01 12:30:00.123", "2025-06-01 08:00:00"},
        {"00", "FF", "CAFE"},
        {"1", "1.0", "1.00", "\"a\"", "\"A\"", "true", "{\"x\":1}", "[1,2]", "null", "128", "\"128\""},
        {"{\"k\":\"v\"}", "{\"k\":\"V\"}", "{}", "{\"k\":null,\"n\":1.50}"},
        {"[]", "[1,\"a\"]", "[1,\"A\"]", "[null]"}};
    /** Literals a filter compares each column with. */
    private static final String[][] LITERALS = {
        {"1", "128", "'127'", "1.0"}, {"1.1", "1.10", "0"}, {"0", "0.5", "'NaN'::FLOAT"},
        {"'a'", "'A'", "'ACTIVE'", "''", "'" + LONG_TEXT + "x'"}, {"'a'", "'A'"}, {"TRUE", "FALSE"},
        {"'2024-01-01'", "'2024-02-29'::DATE"}, {"'12:30:00.123'::TIME"},
        {"'2024-01-01 00:00:00'", "'2025-06-01 08:00:00'::TIMESTAMP_NTZ"},
        {"'2024-01-01 00:00:00 +01:00'::TIMESTAMP_TZ", "'2023-12-31 23:00:00 +00:00'::TIMESTAMP_TZ"},
        {"'2024-01-01 12:30:00.123'::TIMESTAMP_LTZ"}, {"TO_BINARY('FF', 'HEX')"},
        {"1", "'a'", "TRUE", "128"}, {"PARSE_JSON('{\"k\":\"v\"}')::OBJECT"}, {"PARSE_JSON('[1,\"a\"]')::ARRAY"}};

    private ConcurrentDatabaseEngine sharing;
    private ConcurrentDatabaseEngine plain;
    private SessionContext sharingSession;
    private SessionContext plainSession;
    private int compared;
    private int refused;

    private static ConcurrentDatabaseEngine engine(final boolean parallelWrites, final boolean sharedCells) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_STORAGE_SHARED_CELLS, String.valueOf(sharedCells));
        properties.setProperty("dynamicTables.verifyDelta", "true");
        return new ConcurrentDatabaseEngine(new EngineConfig(properties));
    }

    @AfterEach
    public void tearDown() {
        if (sharing != null) {
            sharing.shutdown();
            sharing = null;
        }
        if (plain != null) {
            plain.shutdown();
            plain = null;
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
        final String answered = answer(sharing, sharingSession, sql);
        assertEquals(answer(plain, plainSession, sql), answered, sql);
        compared++;
        if (answered.startsWith("REFUSED")) {
            refused++;
        }
        return answered;
    }

    /** Runs a statement that must succeed on both engines. */
    private void write(final String sql) {
        sharing.execute(sql, sharingSession);
        plain.execute(sql, plainSession);
    }

    private static String quoted(final String text) {
        return text == null ? "NULL" : "'" + text.replace("'", "''") + "'";
    }

    /** Stores rows whose cells are drawn from each column's few values, a NULL now and then. */
    private void fill(final String table, final Random random, final int from, final int rows) {
        int id = from;
        while (id < from + rows) {
            final StringBuilder sql = new StringBuilder("INSERT INTO " + table + " SELECT c.$1::INT");
            for (int c = 0; c < COLUMNS.length; c++) {
                sql.append(", ").append(READS[c].replace("@", "c.$" + (c + 2)));
            }
            sql.append(" FROM (VALUES ");
            for (int i = 0; i < 150 && id < from + rows; i++, id++) {
                sql.append(i == 0 ? "" : ", ").append('(').append(quoted(String.valueOf(id)));
                for (int c = 0; c < COLUMNS.length; c++) {
                    final String[] stored = STORED[c];
                    sql.append(", ").append(quoted(random.nextInt(9) == 0 ? null
                        : stored[random.nextInt(stored.length)]));
                }
                sql.append(')');
            }
            write(sql.append(") c").toString());
        }
    }

    /** Reads a table every way: whole, by each column filtered, grouped, ordered and distinct, joined, windowed. */
    private void ask(final String table, final Random random) {
        both("SELECT * FROM " + table + " ORDER BY id");
        both("SELECT COUNT(*), HASH_AGG(*) FROM " + table);
        for (int c = 0; c < COLUMNS.length; c++) {
            final String column = COLUMNS[c];
            final String[] literals = LITERALS[c];
            final String literal = literals[random.nextInt(literals.length)];
            both("SELECT id, " + column + " FROM " + table + " WHERE " + column + " = " + literal + " ORDER BY id");
            both("SELECT id FROM " + table + " WHERE " + column + " >= " + literal + " ORDER BY id LIMIT 20");
            both("SELECT COUNT(*) FROM " + table + " WHERE " + column + " IS NULL");
            both("SELECT " + column + ", COUNT(*), MIN(id) FROM " + table + " GROUP BY " + column
                + " ORDER BY 3");
            both("SELECT DISTINCT " + column + " FROM " + table + " ORDER BY 1");
            both("SELECT id, " + column + " FROM " + table + " ORDER BY " + column + " DESC NULLS LAST, id LIMIT 30");
            both("SELECT TYPEOF(" + column + "::VARIANT), COUNT(*), MIN(" + column + "::VARCHAR) FROM " + table
                + " GROUP BY 1 ORDER BY 1");
            both("SELECT x.id, y.id FROM " + table + " x JOIN " + table + " y ON x." + column + " = y." + column
                + " AND y.id = x.id + 1 ORDER BY 1");
        }
        both("SELECT id FROM " + table + " WHERE s = 'ACTIVE' AND b = FALSE AND ts >= '2024-01-01 12:00:00'"
            + " ORDER BY id");
        both("SELECT s, b, ts, COUNT(*), SUM(n), MAX(d) FROM " + table + " GROUP BY s, b, ts ORDER BY 1, 2, 3");
        both("SELECT id, s, ROW_NUMBER() OVER (PARTITION BY s, dt ORDER BY ts, id) r FROM " + table
            + " QUALIFY r <= 2 ORDER BY id");
        both("SELECT v:x, o:k::VARCHAR, a[1], TO_JSON(o), id FROM " + table + " WHERE id % 11 = 0 ORDER BY id");
        both("SELECT s FROM " + table + " UNION SELECT ci FROM " + table + " ORDER BY 1");
        both("SELECT n FROM " + table + " INTERSECT SELECT d FROM " + table + " ORDER BY 1");
    }

    /** Refreshes a dynamic table on both engines: what the refresh found and inserted is the same, not when. */
    private void refresh(final String table) {
        final String sql = "ALTER DYNAMIC TABLE " + table + " REFRESH";
        final String answered = answer(sharing, sharingSession, sql);
        final String other = answer(plain, plainSession, sql);
        assertEquals(other.substring(0, other.lastIndexOf("OffsetDateTime:")),
            answered.substring(0, answered.lastIndexOf("OffsetDateTime:")), sql);
        compared++;
    }

    /** Refreshes the dynamic tables and reads them. */
    private void refreshAndRead() {
        refresh("dt_rows");
        refresh("dt_first");
        refresh("dt_below");
        both("SELECT * FROM dt_rows ORDER BY id");
        both("SELECT * FROM dt_first ORDER BY s, id");
        both("SELECT * FROM dt_below ORDER BY 1, 2, 3");
        both("SELECT s, COUNT(*) FROM dt_rows WHERE b = FALSE AND ts >= '2024-01-01 12:00:00' GROUP BY s ORDER BY 1");
        both("SELECT r.id, f.id FROM dt_rows r JOIN dt_first f ON r.s = f.s AND r.ts = f.ts ORDER BY 1, 2");
        both("SELECT id, s, ts, METADATA$ACTION, METADATA$ISUPDATE FROM sd ORDER BY id, 4");
    }

    private void run(final boolean parallelWrites, final long seed) {
        sharing = engine(parallelWrites, true);
        plain = engine(parallelWrites, false);
        sharingSession = sharing.createSession();
        plainSession = plain.createSession();
        write("CREATE DATABASE d");
        write("USE d.PUBLIC");
        write("CREATE WAREHOUSE w");
        final Random random = new Random(seed);
        final StringBuilder columns = new StringBuilder("id INT");
        for (int c = 0; c < COLUMNS.length; c++) {
            columns.append(", ").append(COLUMNS[c]).append(' ').append(TYPES[c]);
        }
        write("CREATE TABLE t (" + columns + ")");
        write("CREATE STREAM st ON TABLE t");
        fill("t", random, 0, 2_600);
        write("CREATE DYNAMIC TABLE dt_rows TARGET_LAG = '1 minute' WAREHOUSE = w AS"
            + " SELECT id, s, b, ts, tz, n, d, v, o FROM t WHERE id % 5 <> 4");
        write("CREATE DYNAMIC TABLE dt_first TARGET_LAG = '1 minute' WAREHOUSE = w AS"
            + " SELECT s, id, ts, d, dt FROM t QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY s, dt ORDER BY id DESC)");
        write("CREATE DYNAMIC TABLE dt_below TARGET_LAG = '1 minute' WAREHOUSE = w AS"
            + " SELECT s, ts, n FROM dt_rows WHERE b");
        write("CREATE STREAM sd ON DYNAMIC TABLE dt_rows");
        ask("t", random);
        refreshAndRead();

        // Rows written with values the columns hold already, cells set to such values, rows removed and merged.
        fill("t", random, 2_600, 500);
        write("UPDATE t SET s = 'ACTIVE', ts = '2024-01-01 12:30:00.123', n = 128 WHERE id % 7 = 3");
        both("SELECT id, s, ts, n FROM t BEFORE(STATEMENT => LAST_QUERY_ID()) WHERE id % 7 = 3 ORDER BY id");
        write("UPDATE t SET tz = '2023-12-31 23:00:00 +00:00', f = 'NaN'::FLOAT, v = PARSE_JSON('1.0')"
            + " WHERE id % 13 = 5");
        write("DELETE FROM t WHERE id % 53 = 7 OR id BETWEEN 1100 AND 1180");
        write("MERGE INTO t USING (SELECT id + 1 AS id, s, ts, d FROM t WHERE id % 17 = 0) u ON t.id = u.id"
            + " WHEN MATCHED THEN UPDATE SET s = u.s, ts = u.ts, d = u.d"
            + " WHEN NOT MATCHED THEN INSERT (id, s, ts, d) VALUES (u.id + 50000, u.s, u.ts, u.d)");
        write("INSERT INTO t SELECT id + 100000, n, d, f, s, ci, b, dt, tm, ts, tz, lz, bin, v, o, a FROM t"
            + " WHERE id % 19 = 1");
        ask("t", random);
        both("SELECT id, s, ts, n, METADATA$ACTION, METADATA$ISUPDATE FROM st ORDER BY id, 5");
        both("SELECT COUNT(*), HASH_AGG(*) FROM t AT(OFFSET => 0)");
        refreshAndRead();

        // Inside a transaction, which sees its own rows; rolled back; then one that commits.
        write("BEGIN");
        fill("t", random, 200_000, 120);
        write("UPDATE t SET s = 'INACTIVE', dt = '2024-02-29' WHERE id % 89 = 5");
        write("DELETE FROM t WHERE id % 71 = 9");
        ask("t", random);
        write("ROLLBACK");
        ask("t", random);
        write("BEGIN");
        write("DELETE FROM t WHERE id % 61 = 2");
        fill("t", random, 300_000, 80);
        write("UPDATE t SET ci = 'A', tm = '23:59:59' WHERE id % 83 = 4");
        write("COMMIT");
        ask("t", random);
        refreshAndRead();

        // A clone, a table made of a query, a column added and one dropped: the cells stand under other numbers.
        write("CREATE TABLE cloned CLONE t");
        write("CREATE TABLE made AS SELECT * FROM t WHERE id % 3 = 0");
        write("UPDATE cloned SET s = 'a' WHERE id % 5 = 0");
        ask("cloned", random);
        ask("made", random);
        write("ALTER TABLE made ADD COLUMN x VARCHAR");
        write("UPDATE made SET x = s WHERE id % 2 = 0");
        write("ALTER TABLE made DROP COLUMN n");
        write("INSERT INTO made (id, d, s, ts, x) SELECT id + 400000, d, s, ts, 'ACTIVE' FROM t WHERE id % 23 = 0");
        both("SELECT * FROM made ORDER BY id");
        both("SELECT x, d, COUNT(*) FROM made GROUP BY x, d ORDER BY 1, 2");

        write("TRUNCATE TABLE t");
        refreshAndRead();
        fill("t", random, 500_000, 700);
        ask("t", random);
        refreshAndRead();
        both("SELECT COUNT(*) FROM dt_rows AT(OFFSET => 0)");

        assertTrue(compared > 900, "answers compared: " + compared);
        assertTrue(refused < compared / 4, "refusals compared: " + refused + " of " + compared);
        // The engine that shares stored cells did, and the other stored every row as it was written.
        final TableStorage shared = sharing.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T");
        final TableStorage own = plain.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T");
        assertTrue(shared.sharedCells() > 10_000, "cells shared: " + shared.sharedCells());
        assertEquals(0L, own.sharedCells());
        final DynamicTable refreshed = sharing.getEngine().getCatalog().getDatabase("D").getSchema("PUBLIC")
            .getDynamicTable("DT_ROWS");
        final DynamicTable left = plain.getEngine().getCatalog().getDatabase("D").getSchema("PUBLIC")
            .getDynamicTable("DT_ROWS");
        assertTrue(refreshed.sharedCells().sharedCells() > 1_000, "cells shared: "
            + refreshed.sharedCells().sharedCells());
        assertEquals(0L, left.sharedCells().sharedCells());
    }

    @Test
    public void everyStatementAnswersTheSameWithStoredCellsSharedAndWithout() {
        run(false, 1L);
    }

    @Test
    public void theSameWhereStatementsApplyBesideEachOther() {
        run(true, 2L);
    }
}
