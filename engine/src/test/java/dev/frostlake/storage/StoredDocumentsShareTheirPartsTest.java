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

import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.query.MeasuredCellsTestSupport;
import dev.frostlake.values.SharedObjects;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rows of a table share what their documents hold alike. A row loaded from a file or read by PARSE_JSON holds
 * the inner objects and arrays another row holds as that row's own; a statement that changes one row's document
 * builds that row a new one and leaves every other row, and the shared part itself, as they were; and each row
 * still prints its document byte for byte.
 */
public class StoredDocumentsShareTheirPartsTest extends MeasuredCellsTestSupport {

    private static final int ROWS = 30;

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "what a stored row holds is the engine's own");
        engine.execute("CREATE STAGE docs");
        engine.execute("CREATE FILE FORMAT docs_json TYPE = JSON");
        engine.execute("CREATE TABLE raw (row_id NUMBER, src OBJECT)");
        engine.execute("CREATE TABLE parsed (row_id NUMBER, src VARIANT)");
        final StringBuilder file = new StringBuilder();
        for (int row = 0; row < ROWS; row++) {
            file.append(document(row)).append('\n');
        }
        stageLocalFile("docs", "readings.json", file.toString());
        engine.execute("""
            COPY INTO raw (row_id, src) FROM (SELECT METADATA$FILE_ROW_NUMBER, $1 FROM @docs)
            FILE_FORMAT = (FORMAT_NAME = docs_json)
            """);
        // A file's rows are numbered from one, the documents from nought.
        engine.execute("UPDATE raw SET row_id = row_id - 1");
        for (int row = 0; row < ROWS; row++) {
            engine.execute("INSERT INTO parsed SELECT " + row + ", PARSE_JSON('" + document(row) + "')");
        }
    }

    /** A reading: its id and its score are its own, everything else is what every other reading holds. */
    private static String document(final int row) {
        return "{\"action\":\"UPDATE\",\"reading\":{\"id\":\"reading-" + row + "\",\"origin\":{\"ports\":[22,443],"
            + "\"probe\":null,\"vendor\":\"a vendor of probes\"},\"scan\":{\"kind\":\"AGENTLESS\",\"version\":null},"
            + "\"score\":" + row + ",\"tags\":[\"a\",{\"k\":\"v\"}]}}";
    }

    private List<Row> stored(final String table) {
        return engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA." + table).scan();
    }

    private static JsonNode reading(final List<Row> rows, final int row) {
        return ((VariantValue) rows.get(row).getValue(1)).node().get("reading");
    }

    private void assertEveryRowPrintsItsDocument(final String table) {
        final StringBuilder expected = new StringBuilder();
        for (int row = 0; row < ROWS; row++) {
            expected.append(row > 0 ? " ;; " : "").append(row).append('|').append(document(row));
        }
        assertEquals(expected.toString(), answer("SELECT row_id, TO_JSON(src) FROM " + table + " ORDER BY row_id"));
    }

    private void assertRowsShareTheirParts(final String table, final int except) {
        final List<Row> rows = stored(table);
        assertEquals(ROWS, rows.size());
        final int first = except == 0 ? 1 : 0;
        for (int row = 0; row < rows.size(); row++) {
            final int at = ((Number) rows.get(row).getValue(0)).intValue();
            if (at == except) {
                continue;
            }
            final JsonNode reading = reading(rows, row);
            final JsonNode other = reading(rows, first);
            assertSame(other.get("origin"), reading.get("origin"), table + " row " + at);
            assertSame(other.get("origin").get("ports"), reading.get("origin").get("ports"), table + " row " + at);
            assertSame(other.get("scan"), reading.get("scan"), table + " row " + at);
            assertSame(other.get("tags"), reading.get("tags"), table + " row " + at);
            assertTrue(SharedObjects.isShared(reading.get("origin")), table + " row " + at);
            assertTrue(SharedObjects.isShared(reading.get("tags").get(1)), table + " row " + at);
            if (row != first) {
                assertNotSame(other, reading, table + " row " + at);
            }
        }
    }

    @Test
    public void theRowsOfAFileShareWhatTheirDocumentsHoldAlike() {
        assertRowsShareTheirParts("RAW", -1);
        assertEveryRowPrintsItsDocument("RAW");
        assertEquals("30|30|1|1|1", answer("""
            SELECT COUNT(*), COUNT(DISTINCT src), COUNT(DISTINCT src:reading.origin), COUNT(DISTINCT src:reading.scan),
                   COUNT(DISTINCT src:reading.tags) FROM raw
            """));
    }

    @Test
    public void theRowsPARSEJSONReadsShareWhatTheirDocumentsHoldAlike() {
        assertRowsShareTheirParts("PARSED", -1);
        assertEveryRowPrintsItsDocument("PARSED");
        assertEquals("30", answer("SELECT COUNT(*) FROM raw r JOIN parsed p ON r.src = p.src AND r.row_id = p.row_id"));
    }

    @Test
    public void aRowWrittenToIsBuiltAnewAndTheOthersAreAsTheyWere() {
        final String[][] changes = {
            {"OBJECT_INSERT(src, 'added', 1)", "\"added\":1"},
            {"OBJECT_INSERT(src, 'reading', OBJECT_INSERT(src:reading, 'origin', "
                + "OBJECT_INSERT(src:reading.origin, 'vendor', 'another', TRUE), TRUE), TRUE)", "\"vendor\":\"another\""},
            {"OBJECT_INSERT(src, 'reading', OBJECT_INSERT(src:reading, 'origin', "
                + "OBJECT_DELETE(src:reading.origin, 'probe', 'ports'), TRUE), TRUE)", "\"origin\":{\"vendor\":\"a vendor of probes\"}"},
            {"OBJECT_INSERT(src, 'reading', OBJECT_INSERT(src:reading, 'tags', "
                + "ARRAY_APPEND(src:reading.tags, 'appended'), TRUE), TRUE)", "\"tags\":[\"a\",{\"k\":\"v\"},\"appended\"]"},
            {"OBJECT_INSERT(src, 'reading', OBJECT_INSERT(src:reading, 'tags', "
                + "ARRAY_INSERT(src:reading.tags, 0, src:reading.origin.ports), TRUE), TRUE)",
                "\"tags\":[[22,443],\"a\",{\"k\":\"v\"}]"},
            {"OBJECT_INSERT(src, 'reading', OBJECT_INSERT(src:reading, 'tags', "
                + "ARRAY_REMOVE_AT(ARRAY_PREPEND(src:reading.tags, 0), 1), TRUE), TRUE)", "\"tags\":[0,{\"k\":\"v\"}]"},
            {"OBJECT_INSERT(src, 'reading', OBJECT_INSERT(src:reading, 'origin', "
                + "OBJECT_INSERT(src:reading.origin, 'ports', ARRAY_CAT(src:reading.origin.ports, "
                + "ARRAY_CONSTRUCT(8080)), TRUE), TRUE), TRUE)", "\"ports\":[22,443,8080]"},
            {"OBJECT_INSERT(src, 'reading', OBJECT_PICK(src:reading, 'id', 'scan'), TRUE)",
                "{\"action\":\"UPDATE\",\"reading\":{\"id\":\"reading-4\",\"scan\":{\"kind\":\"AGENTLESS\",\"version\":null}}}"},
            {"OBJECT_INSERT(src, 'reading', OBJECT_INSERT(src:reading, 'scan', "
                + "OBJECT_INSERT(src:reading.scan, 'version', src:reading.tags[1], TRUE), TRUE), TRUE)",
                "\"scan\":{\"kind\":\"AGENTLESS\",\"version\":{\"k\":\"v\"}}"},
        };
        for (final String table : new String[] {"raw", "parsed"}) {
            for (final String[] change : changes) {
                assertEngineAnswer("1|0", "UPDATE " + table + " SET src = " + change[0] + " WHERE row_id = 4");
                final String written = answer("SELECT TO_JSON(src) FROM " + table + " WHERE row_id = 4");
                assertTrue(written.contains(change[1]), change[0] + " wrote " + written);
                // Every other row holds the parts it held, the very objects, and prints what it printed.
                assertRowsShareTheirParts(table.toUpperCase(Locale.ROOT), 4);
                assertEquals("29|1|1|1", answer("SELECT COUNT(*), COUNT(DISTINCT src:reading.origin), "
                    + "COUNT(DISTINCT src:reading.scan), COUNT(DISTINCT src:reading.tags) FROM " + table
                    + " WHERE row_id <> 4"));
                engine.execute("UPDATE " + table + " SET src = PARSE_JSON('" + document(4) + "') WHERE row_id = 4");
                assertEveryRowPrintsItsDocument(table);
            }
        }
    }

    @Test
    public void whatIsBuiltFromASharedPartIsReadAndTheRowsStayAsTheyWere() {
        assertEquals("[\"a\",{\"k\":\"v\"},1]|[22,443,22,443]|{\"ports\":[22,443],\"vendor\":\"a vendor of probes\"}", answer("""
            SELECT TO_JSON(ARRAY_APPEND(src:reading.tags, 1)), TO_JSON(ARRAY_CAT(src:reading.origin.ports,
                   src:reading.origin.ports)), TO_JSON(OBJECT_DELETE(src:reading.origin, 'probe'))
            FROM raw WHERE row_id = 2
            """));
        assertEquals("30|60|60", answer("""
            SELECT COUNT(DISTINCT r.row_id), COUNT(*), SUM(ARRAY_SIZE(ARRAY_APPEND(r.src:reading.tags, f.value)) - 2)
            FROM raw r, LATERAL FLATTEN(input => r.src:reading.tags) f
            """));
        assertEquals("1|30", answer("""
            SELECT COUNT(*), MAX(n) FROM (SELECT src:reading.origin AS o, COUNT(*) AS n FROM raw GROUP BY 1)
            """));
        assertEquals("30", answer("""
            SELECT ARRAY_SIZE(ARRAY_AGG(OBJECT_INSERT(src:reading.scan, 'row', row_id))) FROM parsed
            """));
        assertEquals("[\"AGENTLESS\",\"AGENTLESS\"]", answer("""
            SELECT TO_JSON(TRANSFORM(ARRAY_CONSTRUCT(src:reading.scan, src:reading.scan), s -> s:kind))
            FROM parsed WHERE row_id = 7
            """));
        assertRowsShareTheirParts("RAW", -1);
        assertRowsShareTheirParts("PARSED", -1);
        assertEveryRowPrintsItsDocument("RAW");
        assertEveryRowPrintsItsDocument("PARSED");
    }

    @Test
    public void aDynamicTableAndACopyOfTheRowsHoldTheSharedPartsToo() {
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS parts_wh");
        try {
            engine.execute("""
                CREATE DYNAMIC TABLE latest TARGET_LAG = '1 day' WAREHOUSE = parts_wh AS
                SELECT row_id, src:reading.origin AS origin, src:reading::OBJECT AS reading FROM raw
                """);
            engine.execute("CREATE TABLE copied AS SELECT row_id, src FROM raw");
            final DynamicTable latest = engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA")
                .getDynamicTable("LATEST");
            final List<Row> raw = stored("RAW");
            for (int row = 0; row < ROWS; row++) {
                final JsonNode origin = reading(raw, row).get("origin");
                assertSame(origin, ((VariantValue) latest.lastRefresh().rowAt(row).get(1)).node(), "row " + row);
                assertSame(reading(raw, row), ((VariantValue) latest.lastRefresh().rowAt(row).get(2)).node());
                assertSame(reading(raw, 0).get("origin"), origin);
            }
            assertRowsShareTheirParts("COPIED", -1);
            engine.execute("UPDATE copied SET src = OBJECT_INSERT(src, 'x', 1) WHERE row_id = 4");
            assertRowsShareTheirParts("RAW", -1);
            assertEveryRowPrintsItsDocument("RAW");
            assertEquals("30|1", answer("SELECT COUNT(*), COUNT(DISTINCT origin) FROM latest"));
        } finally {
            engine.execute("DROP WAREHOUSE IF EXISTS parts_wh");
        }
    }
}
