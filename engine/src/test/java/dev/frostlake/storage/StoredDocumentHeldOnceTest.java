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
import dev.frostlake.values.CompactNodes;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stored document is held once. A row loaded from a JSON file keeps its document's tree and no text of it, the
 * rows of one file share their keys, a row derived from a part of a document shares that part, and nothing a query
 * asks of the rows - a path, a text, a comparison, a grouping - leaves more with them.
 */
public class StoredDocumentHeldOnceTest extends MeasuredCellsTestSupport {

    private static final int ROWS = 40;

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "what a stored row holds is the engine's own");
        engine.execute("CREATE STAGE docs");
        engine.execute("CREATE FILE FORMAT docs_json TYPE = JSON");
        engine.execute("CREATE TABLE raw (row_id NUMBER, reading_id VARCHAR, action VARCHAR, src OBJECT)");
        final StringBuilder file = new StringBuilder();
        for (int row = 0; row < ROWS; row++) {
            file.append(document(row)).append('\n');
        }
        stageLocalFile("docs", "readings.json", file.toString());
        engine.execute("""
            COPY INTO raw (row_id, reading_id, action, src)
            FROM (SELECT METADATA$FILE_ROW_NUMBER, $1:reading.id::VARCHAR, $1:action::VARCHAR, $1 FROM @docs)
            FILE_FORMAT = (FORMAT_NAME = docs_json)
            """);
    }

    private static String document(final int row) {
        return "{\"action\":\"UPDATE\",\"reading\":{\"id\":\"reading-" + row + "\",\"state\":\""
            + (row % 2 == 0 ? "ACTIVE" : "FIXED") + "\",\"origin\":{\"vendor\":\"a vendor of probes\",\"probe\":null},"
            + "\"discovery\":{\"first_observed_at\":\"2024-11-18T00:00:03.384Z\",\"scan\":{\"type\":\"AGENTLESS\","
            + "\"version\":null}},\"scores\":[" + row + ",2.5],\"severity\":\"" + (row % 4 == 0 ? "HIGH" : "LOW")
            + "\"}}";
    }

    private List<Row> stored(final String table) {
        return engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA." + table).scan();
    }

    private static VariantValue document(final List<Row> rows, final int row, final int column) {
        return (VariantValue) rows.get(row).getValue(column);
    }

    private void assertEveryDocumentHeldOnce(final String table, final int column) {
        final List<Row> rows = stored(table);
        assertEquals(ROWS, rows.size());
        for (int row = 0; row < rows.size(); row++) {
            assertTrue(document(rows, row, column).holdsTreeAlone(), table + " row " + row);
        }
    }

    @Test
    public void aLoadedRowKeepsItsDocumentsTreeAndNoTextOfIt() {
        assertEveryDocumentHeldOnce("RAW", 3);
        assertEquals("reading-7|UPDATE|FIXED", answer(
            "SELECT reading_id, action, src:reading.state::VARCHAR FROM raw WHERE row_id = 8"));
    }

    @Test
    public void theRowsOfAFileShareTheirKeysAndTheirRepeatedWords() {
        final List<Row> rows = stored("RAW");
        final VariantValue first = document(rows, 0, 3);
        for (int row = 1; row < rows.size(); row++) {
            final VariantValue other = document(rows, row, 3);
            assertTrue(CompactNodes.shareKeys(first.node(), other.node()), "row " + row);
            assertTrue(CompactNodes.shareKeys(first.node().get("reading"), other.node().get("reading")));
            assertTrue(CompactNodes.shareKeys(first.node().get("reading").get("discovery").get("scan"),
                other.node().get("reading").get("discovery").get("scan")));
            assertSame(first.node().get("action"), other.node().get("action"));
            assertSame(first.node().get("reading").get("origin").get("vendor"),
                other.node().get("reading").get("origin").get("vendor"));
            assertNotSame(first.node().get("reading").get("id"), other.node().get("reading").get("id"));
        }
    }

    @Test
    public void whatQueriesAskOfTheRowsLeavesNoTextWithThem() {
        assertEquals("ACTIVE|20 ;; FIXED|20", answer(
            "SELECT src:reading.state::VARCHAR s, COUNT(*) FROM raw GROUP BY 1 ORDER BY 1"));
        assertEquals("40|40", answer("SELECT COUNT(*), COUNT(DISTINCT src) FROM raw"));
        assertEquals("40", answer("SELECT COUNT(*) FROM (SELECT src, COUNT(*) FROM raw GROUP BY src)"));
        assertEquals("40", answer("SELECT COUNT(*) FROM raw a JOIN raw b ON a.src = b.src"));
        assertEquals("40|" + ROWS * 6, answer(
            "SELECT COUNT(DISTINCT row_id), COUNT(*) FROM raw, LATERAL FLATTEN(input => src:reading) f"));
        assertEquals(String.valueOf(document(3).length()), answer(
            "SELECT LENGTH(TO_JSON(src)) FROM raw WHERE reading_id = 'reading-3'"));
        assertEquals(document(5), answer("SELECT TO_JSON(src) FROM raw WHERE reading_id = 'reading-5'"));
        assertEquals("40", String.valueOf(engine.executeQuery("SELECT src FROM raw ORDER BY row_id").getRowCount()));
        assertEquals("40", answer("SELECT COUNT(src::VARCHAR) FROM raw"));
        assertEquals("10", answer("SELECT COUNT(*) FROM raw WHERE src:reading.severity = 'HIGH'"));
        assertEquals("40", answer("SELECT COUNT(*) FROM raw WHERE src = src"));
        assertEquals("40", answer("SELECT COUNT(*) FROM (SELECT * FROM raw ORDER BY src)"));
        assertEveryDocumentHeldOnce("RAW", 3);
    }

    @Test
    public void aRowDerivedFromAPartOfADocumentSharesThePart() {
        engine.execute("""
            CREATE TABLE derived AS
            SELECT row_id, src:reading::OBJECT AS attributes, src:reading.discovery AS discovery FROM raw
            """);
        assertEveryDocumentHeldOnce("DERIVED", 1);
        final List<Row> raw = stored("RAW");
        final List<Row> derived = stored("DERIVED");
        for (int row = 0; row < ROWS; row++) {
            assertEquals(raw.get(row).getValue(0), derived.get(row).getValue(0));
            assertSame(document(raw, row, 3).node().get("reading"), document(derived, row, 1).node(), "row " + row);
            assertSame(document(raw, row, 3).node().get("reading").get("discovery"),
                document(derived, row, 2).node(), "row " + row);
        }
        assertEquals("40", answer(
            "SELECT COUNT(*) FROM raw r JOIN derived d ON r.row_id = d.row_id AND r.src:reading = d.attributes"));
        assertEveryDocumentHeldOnce("DERIVED", 1);
        assertEveryDocumentHeldOnce("RAW", 3);
    }

    @Test
    public void aDynamicTablesRowsShareTheDocumentsPartsThroughItsRefreshes() {
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS docs_wh");
        engine.execute("""
            CREATE DYNAMIC TABLE latest TARGET_LAG = '1 hour' WAREHOUSE = docs_wh REFRESH_MODE = INCREMENTAL AS
            SELECT row_id, reading_id, src:reading::OBJECT AS attributes FROM raw
            QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY reading_id ORDER BY row_id DESC)
            """);
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        engine.execute("INSERT INTO raw SELECT row_id + 100, reading_id, action, src FROM raw WHERE row_id <= 5");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("40", answer("SELECT COUNT(*) FROM latest"));
        final DynamicTable latest = engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA")
            .getDynamicTable("LATEST");
        final List<Row> raw = stored("RAW");
        int shared = 0;
        for (final List<Object> held : latest.lastRefresh().getRows()) {
            final VariantValue attributes = (VariantValue) held.get(2);
            assertTrue(attributes.holdsTreeAlone());
            for (final Row row : raw) {
                if (((VariantValue) row.getValue(3)).node().get("reading") == attributes.node()) {
                    shared++;
                    break;
                }
            }
        }
        assertEquals(40, shared);
        engine.execute("DROP WAREHOUSE IF EXISTS docs_wh");
    }

    @Test
    public void aDocumentParsedIntoARowIsHeldTheSameWay() {
        engine.execute("CREATE TABLE parsed (id NUMBER, doc VARIANT)");
        engine.execute("INSERT INTO parsed SELECT row_id, PARSE_JSON(TO_JSON(src)) FROM raw");
        assertEveryDocumentHeldOnce("PARSED", 1);
        final List<Row> parsed = stored("PARSED");
        assertTrue(CompactNodes.shareKeys(document(parsed, 0, 1).node().get("reading"),
            document(parsed, 1, 1).node().get("reading")));
        assertEquals("40", answer("SELECT COUNT(*) FROM parsed p JOIN raw r ON p.id = r.row_id AND p.doc = r.src"));
        assertEveryDocumentHeldOnce("PARSED", 1);
    }
}
