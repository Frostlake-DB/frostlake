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

import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.query.MeasuredCellsTestSupport;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The refreshes a dynamic table keeps for reads at a past point hold a row once: a refresh that finds nothing new
 * keeps the list of the refresh before it, one that changes some rows keeps the others as the refresh before holds
 * them, and a read at any kept point answers what it answered.
 */
public class DynamicTableRefreshesShareRowsTest extends MeasuredCellsTestSupport {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "what a kept refresh holds is the engine's own");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS share_wh");
        engine.execute("CREATE OR REPLACE TABLE docs (id INT, doc VARIANT, seen TIMESTAMP_NTZ)");
        engine.execute("""
            INSERT INTO docs
            SELECT SEQ4(), OBJECT_CONSTRUCT('id', SEQ4(), 'kind', 'a kind of thing', 'tags', ARRAY_CONSTRUCT(1, 2)),
                   '2026-01-01 00:00:00'::TIMESTAMP_NTZ
            FROM TABLE(GENERATOR(ROWCOUNT => 30))
            """);
        engine.execute("""
            CREATE OR REPLACE DYNAMIC TABLE latest TARGET_LAG = '1 day' WAREHOUSE = share_wh AS
            SELECT id, doc:kind::VARCHAR AS kind, doc, seen FROM docs
            QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY doc:id ORDER BY id DESC)
            """);
    }

    @Override
    protected void teardownTest() {
        engine.execute("DROP WAREHOUSE IF EXISTS share_wh");
    }

    private List<DynamicTableRefresh> refreshes() {
        final DynamicTable latest = engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA")
            .getDynamicTable("LATEST");
        return latest.getRefreshes();
    }

    private static List<Object> row(final Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    @Test
    public void aRefreshThatFindsNothingNewKeepsTheListOfTheOneBefore() {
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        final List<DynamicTableRefresh> kept = refreshes();
        assertEquals(3, kept.size());
        assertTrue(kept.get(1).keepsOneListWith(kept.get(0)));
        assertTrue(kept.get(2).keepsOneListWith(kept.get(0)));
        assertEquals(30, kept.get(2).rowsSharedWith(kept.get(0)));
        assertEquals("30|29", answer("SELECT COUNT(*), MAX(doc:id::INT) FROM latest"));
    }

    @Test
    public void aRefreshKeepsTheRowsThatDidNotChangeAsTheOneBeforeHoldsThem() {
        engine.execute("INSERT INTO docs SELECT id + 100, doc, seen FROM docs WHERE id < 4");
        engine.execute("INSERT INTO docs SELECT 200, OBJECT_CONSTRUCT('id', 200, 'kind', 'new'), seen FROM docs"
            + " WHERE id = 0");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        final String refreshed = answer("SELECT LAST_QUERY_ID()");
        final List<DynamicTableRefresh> kept = refreshes();
        assertEquals(2, kept.size());
        assertFalse(kept.get(1).keepsOneListWith(kept.get(0)));
        assertEquals(31, kept.get(1).getRows().size());
        assertEquals(26, kept.get(1).rowsSharedWith(kept.get(0)));
        assertEquals("31|200", answer("SELECT COUNT(*), MAX(id) FROM latest"));
        assertEquals("30|29", answer("SELECT COUNT(*), MAX(id) FROM latest BEFORE (STATEMENT => '" + refreshed + "')"));
        engine.execute("DELETE FROM docs WHERE id = 29");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        final String refreshedAgain = answer("SELECT LAST_QUERY_ID()");
        final List<DynamicTableRefresh> after = refreshes();
        assertEquals(30, after.get(2).rowsSharedWith(after.get(1)));
        assertEquals(25, after.get(2).rowsSharedWith(after.get(0)));
        assertEquals("30|200", answer("SELECT COUNT(*), MAX(id) FROM latest"));
        assertEquals("30|29", answer("SELECT COUNT(*), MAX(id) FROM latest AT (STATEMENT => '" + refreshed + "')"));
        assertEquals("31|200", answer("SELECT COUNT(*), MAX(id) FROM latest AT (STATEMENT => '" + refreshedAgain
            + "')"));
        assertEquals("a kind of thing|{\"id\":7,\"kind\":\"a kind of thing\",\"tags\":[1,2]}", answer(
            "SELECT kind, TO_JSON(doc) FROM latest AT (STATEMENT => '" + refreshedAgain + "') WHERE id = 7"));
    }

    @Test
    public void aRowIsSharedOnlyWhereItReadsTheSameEverywhere() {
        final JsonNode one = MAPPER.readTree("{\"n\":1}");
        final DynamicTableRefresh first = new DynamicTableRefresh(1, 1, Arrays.asList(
            row(Long.valueOf(1), "a", VariantValue.ofNode(one)),
            row(Long.valueOf(2), "b", VariantValue.of("{\"n\":2}")),
            row(Long.valueOf(3), "c", new BigDecimal("1.0")),
            row(Long.valueOf(4), "d", Double.valueOf(0.0))));
        final DynamicTableRefresh second = new DynamicTableRefresh(2, 2, Arrays.asList(
            row(Long.valueOf(1), "a", VariantValue.ofNode(MAPPER.readTree("{\"n\":1.0}"))),
            row(Long.valueOf(2), "b", VariantValue.of("{\"n\":2}")),
            row(Long.valueOf(3), "c", new BigDecimal("1.00")),
            row(Long.valueOf(4), "d", Double.valueOf(-0.0)),
            row(Long.valueOf(1), "a", VariantValue.ofNode(one)))).sharing(first);
        assertEquals(2, second.rowsSharedWith(first));
        final List<List<Object>> rows = second.getRows();
        assertEquals("{\"n\":1.0}", ((VariantValue) rows.get(0).get(2)).text());
        assertEquals("1.00", rows.get(2).get(2).toString());
        assertEquals("-0.0", rows.get(3).get(2).toString());
        assertSame(first.getRows().get(0).get(2), rows.get(4).get(2));
        assertSame(first.getRows().get(1).get(2), rows.get(1).get(2));
        assertEquals(5, rows.size());
        assertEquals(2L, second.getSequence());
    }

    @Test
    public void rowsThatMovedAreFoundAmongTheRowsOfTheRefreshBefore() {
        final List<List<Object>> held = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            held.add(row(Long.valueOf(i), "row " + i));
        }
        final DynamicTableRefresh first = new DynamicTableRefresh(1, 1, held,
            Arrays.asList("a", "b", "c", "d", "e", "f"));
        final List<List<Object>> moved = new ArrayList<>();
        for (int i = 5; i >= 1; i--) {
            moved.add(row(Long.valueOf(i), "row " + i));
        }
        moved.add(row(Long.valueOf(9), "row 9"));
        final DynamicTableRefresh second = new DynamicTableRefresh(2, 2, moved,
            Arrays.asList("f", "e", "d", "c", "b", "z")).sharing(first);
        assertEquals(5, second.rowsSharedWith(first));
        assertEquals("[5, row 5]", second.getRows().get(0).toString());
        assertEquals("[9, row 9]", second.getRows().get(5).toString());
        assertEquals("[f, e, d, c, b, z]", second.getRowIds().toString());
        assertSame(first, first.sharing(null));
    }
}
