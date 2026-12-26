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
import dev.frostlake.metastore.model.DynamicTable;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which dynamic tables refresh by the change of their input, and the reason each other one reads its query whole:
 * the table tells the way its last refresh took.
 */
public class DynamicTableRefreshPathTest extends BaseDatabaseTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = pw REFRESH_MODE = INCREMENTAL AS ";

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads what the engine keeps of its own");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS pw");
        engine.execute("CREATE TABLE raw (row_id INT, k VARCHAR, v INT, src VARIANT, items ARRAY)");
        engine.execute("CREATE TABLE other (k VARCHAR, label VARCHAR)");
        engine.execute("INSERT INTO other VALUES ('a', 'A'), ('b', 'B')");
        engine.execute("CREATE VIEW raw_view AS SELECT * FROM raw");
        write(1, "a");
        write(2, "b");
    }

    private void write(final int rowId, final String key) {
        engine.execute("INSERT INTO raw (row_id, k, v, src, items) SELECT " + rowId + ", '" + key + "', " + rowId * 10
            + ", PARSE_JSON('{\"n\": " + rowId + "}'), ARRAY_CONSTRUCT(" + rowId + ", " + (rowId + 1) + ")");
    }

    private DynamicTable table(final String name) {
        return engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getDynamicTable(name);
    }

    /** The way the refresh after a write to the input takes, for a table of the given query. */
    private String pathOf(final String name, final String options, final String query) {
        engine.execute("CREATE DYNAMIC TABLE " + name + options + query);
        assertEquals("FULL: the table's first refresh", table(name.toUpperCase(Locale.ROOT)).getLastRefreshPath());
        write(100, "a");
        engine.execute("ALTER DYNAMIC TABLE " + name + " REFRESH");
        final String path = table(name.toUpperCase(Locale.ROOT)).getLastRefreshPath();
        engine.execute("DELETE FROM raw WHERE row_id = 100");
        engine.execute("DROP DYNAMIC TABLE " + name);
        return path;
    }

    private String pathOf(final String query) {
        return pathOf("judged", OPTIONS, query);
    }

    @Test
    public void theShapesThatFollowTheChangeOfTheirInput() {
        assertEquals("DELTA", pathOf("SELECT row_id, k, v FROM raw"));
        assertEquals("DELTA", pathOf("SELECT * FROM raw"));
        assertEquals("DELTA", pathOf("SELECT r.* EXCLUDE (items), r.v + 1 AS more FROM raw r"));
        assertEquals("DELTA", pathOf("SELECT row_id, src:n::INT AS n, UPPER(k) AS k FROM raw WHERE v > 5"));
        assertEquals("DELTA", pathOf("SELECT row_id, k, CASE WHEN v > 10 THEN 'big' ELSE 'small' END AS size"
            + " FROM test_db.test_schema.raw"));
        assertEquals("DELTA", pathOf("SELECT r.k, f.value::INT AS item FROM raw r, LATERAL FLATTEN(input => r.items) f"));
        assertEquals("DELTA", pathOf("SELECT r.k, f.value::INT AS item FROM raw r, TABLE(FLATTEN(input => r.items)) f"
            + " WHERE f.index = 0"));
        assertEquals("DELTA", pathOf("SELECT row_id, k, v FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)"));
        assertEquals("DELTA", pathOf("SELECT row_id, k, src:n::INT AS number FROM raw r WHERE v > 0"
            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY r.k, v ORDER BY src:n::INT DESC, row_id) = 1"));
        assertEquals("DELTA", pathOf("SELECT row_id AS row_id, k, TRANSFORM(items, i -> i * 2) AS doubled FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)"));
    }

    @Test
    public void aTableThatReadsADynamicTableFollowsItsChange() {
        engine.execute("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT row_id, k, items FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)");
        engine.execute("CREATE DYNAMIC TABLE narrow" + OPTIONS + "SELECT k, row_id FROM latest");
        engine.execute("CREATE DYNAMIC TABLE flat" + OPTIONS
            + "SELECT l.k, e.value::INT AS item FROM latest l, LATERAL FLATTEN(input => l.items) e");
        engine.execute("CREATE DYNAMIC TABLE keyed" + OPTIONS + "SELECT k, row_id FROM latest"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id)");
        write(100, "a");
        engine.execute("ALTER DYNAMIC TABLE narrow REFRESH");
        assertEquals("DELTA", table("LATEST").getLastRefreshPath());
        engine.execute("ALTER DYNAMIC TABLE flat REFRESH");
        engine.execute("ALTER DYNAMIC TABLE keyed REFRESH");
        assertEquals("UNCHANGED", table("LATEST").getLastRefreshPath());
        assertEquals("DELTA", table("NARROW").getLastRefreshPath());
        assertEquals("DELTA", table("FLAT").getLastRefreshPath());
        assertEquals("FULL: a QUALIFY over a dynamic table", table("KEYED").getLastRefreshPath());
    }

    @Test
    public void aScheduledRefreshFollowsTheChangeToo() {
        engine.execute("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT row_id, k FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)");
        write(3, "b");
        // The table is due once its hour has passed.
        assertEquals(1, engine.getTaskScheduler().refreshDueDynamicTables(Instant.now().plus(Duration.ofHours(2))));
        assertEquals("DELTA", table("LATEST").getLastRefreshPath());
        engine.execute("CREATE DYNAMIC TABLE narrow" + OPTIONS + "SELECT k, row_id AS id FROM latest");
        write(4, "c");
        // Both tables are due; the schedule refreshes each, and the table read before the table that reads it.
        assertEquals(2, engine.getTaskScheduler().refreshDueDynamicTables(Instant.now().plus(Duration.ofHours(4))));
        assertEquals("DELTA", table("NARROW").getLastRefreshPath());
        assertEquals("a:1,b:3,c:4", engine.executeQuery("SELECT LISTAGG(k || ':' || id, ',') WITHIN GROUP"
            + " (ORDER BY k) FROM narrow").getRows().get(0).getValue(0));
        assertEquals("INCREMENTAL", engine.executeQuery("SELECT REFRESH_ACTION FROM"
            + " TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'TEST_DB.TEST_SCHEMA.NARROW'))"
            + " WHERE REFRESH_TRIGGER = 'SCHEDULED'").getRows().get(0).getValue(0));
    }

    @Test
    public void theShapesThatReadTheirQueryWhole() {
        assertEquals("FULL: the table refreshes in FULL", pathOf("judged",
            " TARGET_LAG = '1 hour' WAREHOUSE = pw REFRESH_MODE = FULL AS ", "SELECT row_id, k FROM raw"));
        assertEquals("FULL: the query joins",
            pathOf("SELECT r.row_id, o.label FROM raw r JOIN other o ON o.k = r.k"));
        assertEquals("FULL: a FROM item beside the input that is no FLATTEN of its row",
            pathOf("SELECT r.row_id, o.label FROM raw r, other o WHERE o.k = r.k"));
        assertEquals("FULL: the query groups its rows", pathOf("SELECT k, COUNT(*) AS n FROM raw GROUP BY k"));
        assertEquals("FULL: a select item is not computed from its row alone",
            pathOf("SELECT COUNT(*) AS n FROM raw"));
        assertEquals("FULL: the query is a set operation",
            pathOf("SELECT k FROM raw UNION ALL SELECT k FROM other"));
        assertEquals("FULL: the query has DISTINCT, TOP or INTO", pathOf("SELECT DISTINCT k FROM raw"));
        assertEquals("FULL: the query has a common table expression",
            pathOf("WITH r AS (SELECT * FROM raw) SELECT row_id FROM r"));
        assertEquals("FULL: the input is a view", pathOf("SELECT row_id, k FROM raw_view"));
        assertEquals("FULL: the first FROM item is not a relation read whole, as it is now",
            pathOf("SELECT row_id FROM (SELECT * FROM raw) r"));
        assertEquals("FULL: a select item is not computed from its row alone",
            pathOf("SELECT row_id, SUM(v) OVER (PARTITION BY k) AS total FROM raw"));
        assertEquals("FULL: a select item is not computed from its row alone",
            pathOf("SELECT row_id, OBJECT_CONSTRUCT(*) AS whole FROM raw"));
        assertEquals("FULL: a select item builds an object of every column", pathOf("SELECT {*} AS whole FROM raw"));
        assertEquals("FULL: the WHERE condition reads a select item",
            pathOf("SELECT row_id, v * 2 AS twice FROM raw WHERE twice > 10"));
    }

    @Test
    public void theWindowsThatReadTheirQueryWhole() {
        assertEquals("FULL: the QUALIFY condition is not ROW_NUMBER() OVER (…) = 1", pathOf("SELECT row_id, k FROM raw"
            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC) <= 2"));
        assertEquals("FULL: the QUALIFY condition is not ROW_NUMBER() OVER (…) = 1", pathOf("SELECT row_id, k FROM raw"
            + " QUALIFY RANK() OVER (PARTITION BY k ORDER BY row_id DESC) = 1"));
        assertEquals("FULL: the QUALIFY condition is not ROW_NUMBER() OVER (…) = 1", pathOf("SELECT row_id, k FROM raw"
            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC) = 1 AND v > 0"));
        assertEquals("FULL: the window has no PARTITION BY, no ORDER BY, or a frame", pathOf("SELECT row_id, k FROM raw"
            + " QUALIFY ROW_NUMBER() OVER (ORDER BY row_id DESC) = 1"));
        assertEquals("FULL: a PARTITION BY key is not a column of the table", pathOf("SELECT row_id, k FROM raw"
            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY UPPER(k) ORDER BY row_id DESC) = 1"));
        assertEquals("FULL: the QUALIFY condition reads a select item", pathOf("SELECT row_id, k, v * 2 AS twice"
            + " FROM raw QUALIFY ROW_NUMBER() OVER (PARTITION BY k ORDER BY twice DESC) = 1"));
        assertEquals("FULL: the QUALIFY condition reads a select item", pathOf("SELECT row_id, UPPER(k) AS k FROM raw"
            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC) = 1"));
        // A word of the condition that is a select item's name is taken for the item, a path's key included.
        assertEquals("FULL: the QUALIFY condition reads a select item", pathOf("SELECT row_id, k, src:n::INT AS n"
            + " FROM raw QUALIFY ROW_NUMBER() OVER (PARTITION BY k ORDER BY src:n::INT DESC) = 1"));
        assertEquals("FULL: a QUALIFY over more than one FROM item", pathOf("SELECT r.row_id, f.value AS item"
            + " FROM raw r, LATERAL FLATTEN(input => r.items) f"
            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY r.k ORDER BY r.row_id DESC) = 1"));
    }

    @Test
    public void whatOneRefreshFindsBesideTheShape() {
        engine.execute("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT row_id, k, v FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("UNCHANGED", table("LATEST").getLastRefreshPath());
        write(3, "c");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("DELTA", table("LATEST").getLastRefreshPath());
        // Every row of the input replaced: nothing the table holds stays.
        engine.execute("TRUNCATE TABLE raw");
        write(4, "d");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("FULL: every row of the input was replaced", table("LATEST").getLastRefreshPath());
        write(5, "d");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("DELTA", table("LATEST").getLastRefreshPath());
        // A column added to the input: what the query reads beside the rows changed.
        engine.execute("ALTER TABLE raw ADD COLUMN extra INT");
        write(6, "e");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("FULL: a definition the query reads changed", table("LATEST").getLastRefreshPath());
        write(7, "e");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("DELTA", table("LATEST").getLastRefreshPath());
        // Another time zone: a value the earlier refresh computed may read otherwise now.
        engine.execute("ALTER SESSION SET TIMEZONE = 'Asia/Tokyo'");
        write(8, "e");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("FULL: the session's parameters are not those of the last refresh",
            table("LATEST").getLastRefreshPath());
        write(9, "f");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("DELTA", table("LATEST").getLastRefreshPath());
        // A parameter only a client reads changes nothing.
        engine.execute("ALTER SESSION SET QUERY_TAG = 'nightly'");
        write(10, "f");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("DELTA", table("LATEST").getLastRefreshPath());
    }
}
