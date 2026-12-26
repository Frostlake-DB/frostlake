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
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A refresh of an incremental dynamic table whose inputs did not change since its last refresh finds no new data
 * without reading its query, and keeps the rows of the refresh before as they are - where the query's answer depends
 * on nothing but those inputs. A query that reads a sequence, the session, a function a user defined, or a view or a
 * table whose definition changed is read at every refresh, and so is one whose input was written.
 */
public class DynamicTableUnchangedRefreshTest extends BaseDatabaseTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = ur_wh REFRESH_MODE = INCREMENTAL AS ";
    private static final String NO_NEW_DATA = "No new data|0";

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads what the engine keeps of its own");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS ur_wh");
        engine.execute("CREATE TABLE raw (row_id INT, k VARCHAR, src VARIANT)");
        engine.execute("INSERT INTO raw SELECT 1, 'a', PARSE_JSON('{\"v\": 1}')");
        engine.execute("INSERT INTO raw SELECT 2, 'a', PARSE_JSON('{\"v\": 2}')");
        engine.execute("INSERT INTO raw SELECT 3, 'b', PARSE_JSON('{\"v\": 3}')");
    }

    private DynamicTable table(final String name) {
        return engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getDynamicTable(name);
    }

    /** What a refresh answers after the table's name: the statistics and how many tables refreshed. */
    private String refresh(final String table) {
        final Row row = engine.executeQuery("ALTER DYNAMIC TABLE " + table + " REFRESH").getRows().get(0);
        return row.getValue(1) + "|" + row.getValue(2);
    }

    private List<String> rows(final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final List<String> out = new ArrayList<>();
        for (final Row row : rs.getRows()) {
            final StringBuilder line = new StringBuilder();
            for (int i = 0; i < rs.getColumns().size(); i++) {
                line.append(i == 0 ? "" : "|").append(row.getValue(i));
            }
            out.add(line.toString());
        }
        return out;
    }

    /** The actions of a table's refreshes after its creation, oldest first. */
    private List<String> actions(final String name) {
        return rows("SELECT REFRESH_ACTION || '/' || STATISTICS:numInsertedRows || '/' || STATISTICS:numDeletedRows"
            + " FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'TEST_DB.TEST_SCHEMA." + name
            + "')) WHERE REFRESH_TRIGGER = 'MANUAL' ORDER BY REFRESH_START_TIME");
    }

    private void latestPerKey(final String name) {
        engine.execute("CREATE DYNAMIC TABLE " + name + OPTIONS + "SELECT row_id, k, src:v::INT AS v, src AS attributes"
            + " FROM raw QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)");
    }

    @Test
    public void aRefreshThatFindsNoInputChangedReadsNothing() {
        latestPerKey("latest");
        // The creation read the query, and from then on the table knows what it read.
        final long read = table("LATEST").getQueryReads();
        final DynamicTableRefresh before = table("LATEST").lastRefresh();
        assertEquals(NO_NEW_DATA, refresh("latest"));
        assertEquals(NO_NEW_DATA, refresh("latest"));
        assertEquals(NO_NEW_DATA, refresh("latest"));
        assertEquals(read, table("LATEST").getQueryReads(), "nothing the query reads changed: it is not read");
        final DynamicTableRefresh after = table("LATEST").lastRefresh();
        assertTrue(after.holdsRowsOf(before), "the refresh holds the rows of the one before, no copy of them");
        assertTrue(after.getSequence() > before.getSequence());
        assertEquals(Arrays.asList("2|a|2|{\"v\":2}", "3|b|3|{\"v\":3}"),
            rows("SELECT row_id, k, v, TO_JSON(attributes) FROM latest ORDER BY 1"));
        assertEquals(Arrays.asList("NO_DATA/0/0", "NO_DATA/0/0", "NO_DATA/0/0"), actions("LATEST"));
    }

    @Test
    public void aWrittenInputIsReadAgainAndTheRowsThatStayAreKeptOnce() {
        latestPerKey("latest");
        refresh("latest");
        final long read = table("LATEST").getQueryReads();
        final DynamicTableRefresh before = table("LATEST").lastRefresh();
        engine.execute("INSERT INTO raw SELECT 4, 'b', PARSE_JSON('{\"v\": 4}')");
        engine.execute("INSERT INTO raw SELECT 5, 'c', PARSE_JSON('{\"v\": 5}')");
        assertEquals("{\"insertedRows\":2,\"copiedRows\":1,\"deletedRows\":1}|1", refresh("latest"));
        assertEquals(read + 1, table("LATEST").getQueryReads());
        final DynamicTableRefresh after = table("LATEST").lastRefresh();
        assertFalse(after.holdsRowsOf(before));
        assertEquals(Arrays.asList("2|a|2|{\"v\":2}", "4|b|4|{\"v\":4}", "5|c|5|{\"v\":5}"),
            rows("SELECT row_id, k, v, TO_JSON(attributes) FROM latest ORDER BY 1"));
        // The row of key a stayed: the two refreshes hold it once between them.
        assertSame(before.rowAt(0), after.rowAt(0));
        assertEquals(NO_NEW_DATA, refresh("latest"));
        assertEquals(read + 1, table("LATEST").getQueryReads());
        assertEquals(Arrays.asList("NO_DATA/0/0", "INCREMENTAL/2/1", "NO_DATA/0/0"), actions("LATEST"));
    }

    @Test
    public void aRowThatCameAndWentIsReadAndFoundUnchanged() {
        latestPerKey("latest");
        refresh("latest");
        final long read = table("LATEST").getQueryReads();
        engine.execute("INSERT INTO raw SELECT 9, 'z', PARSE_JSON('{\"v\": 9}')");
        engine.execute("DELETE FROM raw WHERE row_id = 9");
        assertEquals(NO_NEW_DATA, refresh("latest"));
        assertEquals(read + 1, table("LATEST").getQueryReads(), "the input was written: the query is read");
        assertEquals(Arrays.asList("NO_DATA/0/0", "INCREMENTAL/0/0"), actions("LATEST"));
        assertEquals(NO_NEW_DATA, refresh("latest"));
        assertEquals(read + 1, table("LATEST").getQueryReads());
    }

    @Test
    public void aProjectionOfAnUnchangedDynamicTableReadsNeitherQuery() {
        latestPerKey("latest");
        engine.execute("CREATE DYNAMIC TABLE latest_index" + OPTIONS + "SELECT k, row_id AS id FROM latest WHERE"
            + " row_id > 0");
        refresh("latest_index");
        final long upstream = table("LATEST").getQueryReads();
        final long downstream = table("LATEST_INDEX").getQueryReads();
        assertEquals(NO_NEW_DATA, refresh("latest_index"));
        assertEquals(NO_NEW_DATA, refresh("latest_index"));
        assertEquals(upstream, table("LATEST").getQueryReads(), "the table read is refreshed first, and reads nothing");
        assertEquals(downstream, table("LATEST_INDEX").getQueryReads());
        engine.execute("INSERT INTO raw SELECT 6, 'd', PARSE_JSON('{\"v\": 6}')");
        assertEquals("{\"insertedRows\":1,\"copiedRows\":0,\"deletedRows\":0}|2", refresh("latest_index"));
        assertEquals(upstream + 1, table("LATEST").getQueryReads());
        assertEquals(downstream + 1, table("LATEST_INDEX").getQueryReads());
        assertEquals(Arrays.asList("a|2", "b|3", "d|6"), rows("SELECT k, id FROM latest_index ORDER BY 1"));
        assertEquals(NO_NEW_DATA, refresh("latest_index"));
        assertEquals(upstream + 1, table("LATEST").getQueryReads());
        assertEquals(downstream + 1, table("LATEST_INDEX").getQueryReads());
    }

    @Test
    public void aViewRedefinedOverUnchangedTablesIsReadAgain() {
        engine.execute("CREATE VIEW raw_v AS SELECT row_id, k FROM raw WHERE k = 'a'");
        engine.execute("CREATE DYNAMIC TABLE of_view" + OPTIONS + "SELECT row_id, k FROM raw_v");
        refresh("of_view");
        assertEquals(NO_NEW_DATA, refresh("of_view"));
        final long read = table("OF_VIEW").getQueryReads();
        engine.execute("CREATE OR REPLACE VIEW raw_v AS SELECT row_id, k FROM raw WHERE k = 'b'");
        assertEquals("{\"insertedRows\":1,\"copiedRows\":0,\"deletedRows\":2}|1", refresh("of_view"));
        assertEquals(read + 1, table("OF_VIEW").getQueryReads());
        assertEquals(Arrays.asList("3|b"), rows("SELECT row_id, k FROM of_view ORDER BY 1"));
        assertEquals(NO_NEW_DATA, refresh("of_view"));
        assertEquals(read + 1, table("OF_VIEW").getQueryReads());
    }

    @Test
    public void aQueryThatCallsAUsersFunctionIsReadAtEveryRefresh() {
        engine.execute("CREATE FUNCTION ur_scale(x INT) RETURNS INT AS 'x * 10'");
        engine.execute("CREATE DYNAMIC TABLE scaled" + OPTIONS + "SELECT row_id, ur_scale(row_id) AS s FROM raw");
        refresh("scaled");
        final long read = table("SCALED").getQueryReads();
        assertEquals(NO_NEW_DATA, refresh("scaled"));
        assertEquals(read + 1, table("SCALED").getQueryReads());
        engine.execute("CREATE OR REPLACE FUNCTION ur_scale(x INT) RETURNS INT AS 'x * 100'");
        assertEquals("{\"insertedRows\":3,\"copiedRows\":0,\"deletedRows\":3}|1", refresh("scaled"));
        assertEquals(Arrays.asList("1|100", "2|200", "3|300"), rows("SELECT row_id, s FROM scaled ORDER BY 1"));
    }

    @Test
    public void aQueryThatReadsTheSessionIsReadAtEveryRefresh() {
        engine.execute("SET ur_floor = 1");
        engine.execute("CREATE DYNAMIC TABLE floored" + OPTIONS + "SELECT row_id FROM raw WHERE row_id > $ur_floor");
        refresh("floored");
        final long read = table("FLOORED").getQueryReads();
        engine.execute("SET ur_floor = 2");
        assertEquals("{\"insertedRows\":0,\"copiedRows\":1,\"deletedRows\":1}|1", refresh("floored"));
        assertEquals(read + 1, table("FLOORED").getQueryReads());
        assertEquals(Arrays.asList("3"), rows("SELECT row_id FROM floored ORDER BY 1"));
    }

    @Test
    public void aQueryThatDrawsFromASequenceIsReadAtEveryRefresh() {
        engine.execute("CREATE SEQUENCE ur_seq");
        engine.execute("CREATE DYNAMIC TABLE numbered" + OPTIONS + "SELECT row_id, ur_seq.NEXTVAL AS n FROM raw");
        refresh("numbered");
        final long read = table("NUMBERED").getQueryReads();
        refresh("numbered");
        refresh("numbered");
        assertEquals(read + 2, table("NUMBERED").getQueryReads());
    }

    @Test
    public void aScheduledRefreshThatFindsNoInputChangedReadsNothing() {
        latestPerKey("latest");
        engine.execute("CREATE DYNAMIC TABLE latest_index" + OPTIONS + "SELECT k, row_id AS id FROM latest");
        final long upstream = table("LATEST").getQueryReads();
        final long downstream = table("LATEST_INDEX").getQueryReads();
        // Both tables are due once their hour has passed; the schedule refreshes each, and the table read first.
        assertEquals(2, engine.getTaskScheduler().refreshDueDynamicTables(Instant.now().plus(Duration.ofHours(2))));
        assertEquals(upstream, table("LATEST").getQueryReads());
        assertEquals(downstream, table("LATEST_INDEX").getQueryReads());
        assertEquals(Arrays.asList("LATEST|NO_DATA", "LATEST_INDEX|NO_DATA"),
            rows("SELECT DISTINCT NAME, REFRESH_ACTION FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY())"
                + " WHERE REFRESH_TRIGGER = 'SCHEDULED' ORDER BY 1"));
        engine.execute("INSERT INTO raw SELECT 7, 'e', PARSE_JSON('{\"v\": 7}')");
        assertEquals(2, engine.getTaskScheduler().refreshDueDynamicTables(Instant.now().plus(Duration.ofHours(2))));
        assertEquals(Arrays.asList("a|2", "b|3", "e|7"), rows("SELECT k, id FROM latest_index ORDER BY 1"));
        assertEquals(upstream + 1, table("LATEST").getQueryReads());
        assertEquals(downstream + 1, table("LATEST_INDEX").getQueryReads());
    }

    @Test
    public void aTableRefreshedInFullKeepsItsRowsWhateverItsQueryCalls() {
        engine.execute("CREATE DYNAMIC TABLE stamped TARGET_LAG = '1 hour' WAREHOUSE = ur_wh REFRESH_MODE = FULL AS"
            + " SELECT row_id, RANDOM() AS r FROM raw");
        final long read = table("STAMPED").getQueryReads();
        final List<String> held = rows("SELECT row_id, r FROM stamped ORDER BY 1");
        final DynamicTableRefresh before = table("STAMPED").lastRefresh();
        assertEquals(NO_NEW_DATA, refresh("stamped"));
        assertEquals(read, table("STAMPED").getQueryReads());
        assertTrue(table("STAMPED").lastRefresh().holdsRowsOf(before));
        assertEquals(held, rows("SELECT row_id, r FROM stamped ORDER BY 1"));
    }
}
