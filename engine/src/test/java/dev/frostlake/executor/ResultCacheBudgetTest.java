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
package dev.frostlake.executor;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.VariantType;
import dev.frostlake.values.VariantValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The results kept for RESULT_SCAN are bounded by the cells they hold as well as by their number: past the budget
 * the oldest results are let go, and each session's latest result stays however large it is.
 */
public class ResultCacheBudgetTest {

    /** A one-column result of {@code rows} rows. */
    private static ResultSet rows(final int rows) {
        final List<Row> data = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            data.add(new Row(Integer.valueOf(i)));
        }
        return new ResultSet(Collections.singletonList(new ResultSetColumn("X", new NumericType("NUMBER", 38, 0))),
            data);
    }

    @Test
    public void theOldestResultsGoPastTheBudget() {
        final QueryResultCache cache = new QueryResultCache(500, 10);
        final String first = cache.cacheResult("SELECT 1", rows(6));
        final String second = cache.cacheResult("SELECT 2", rows(3));
        assertTrue(cache.hasResult(first));
        final String third = cache.cacheResult("SELECT 3", rows(4));
        assertFalse(cache.hasResult(first), "the oldest result goes once the cells pass the budget");
        assertTrue(cache.hasResult(second));
        assertTrue(cache.hasResult(third));
    }

    @Test
    public void aSessionsLatestResultStaysHoweverLarge() {
        final QueryResultCache cache = new QueryResultCache(500, 10);
        final String small = cache.cacheResult("SELECT 1", rows(2));
        final String large = cache.cacheResult("SELECT 2", rows(50));
        assertFalse(cache.hasResult(small));
        assertTrue(cache.hasResult(large), "the latest result is what RESULT_SCAN(LAST_QUERY_ID()) reads");
    }

    /** A one-column result of {@code rows} documents, each with a text of {@code length} characters. */
    private static ResultSet documents(final int rows, final int length) {
        final List<Row> data = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            data.add(new Row(VariantValue.ofNode(new ObjectMapper().createObjectNode().put("n", i)
                .put("text", "x".repeat(length)))));
        }
        return new ResultSet(Collections.singletonList(new ResultSetColumn("X", VariantType.VARIANT)), data);
    }

    @Test
    public void theOldestResultsGoPastTheBytes() {
        final QueryResultCache cache = new QueryResultCache(500, 1_000_000, 3_000_000);
        final String first = cache.cacheResult("SELECT 1", documents(1000, 1000));
        final String second = cache.cacheResult("SELECT 2", documents(1000, 1000));
        assertTrue(cache.hasResult(first));
        final String third = cache.cacheResult("SELECT 3", documents(1000, 1000));
        assertFalse(cache.hasResult(first), "three thousand documents of a thousand characters pass three million bytes");
        assertTrue(cache.hasResult(second));
        assertTrue(cache.hasResult(third));
        assertEquals(first, cache.getQueryId(1), "the statement's ID stays in the session's history");
        assertNull(cache.getResult(first));
        final String fourth = cache.cacheResult("SELECT 4", documents(10, 1_000_000));
        assertEquals(1, cache.size(), "the latest result stays however large");
        assertTrue(cache.hasResult(fourth));
        cache.clear();
        final String after = cache.cacheResult("SELECT 5", documents(1000, 1000));
        cache.cacheResult("SELECT 6", rows(1));
        assertTrue(cache.hasResult(after), "a cleared cache counts from nothing");
    }

    @Test
    public void aResultLetGoIsNamedAsOneThatIsNotThere() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_QUERY_RESULT_CACHE_LIMIT_MB, "1");
        final DatabaseEngine engine = new DatabaseEngine(config);
        engine.executeQuery("SELECT REPEAT('x', 1000) AS t FROM TABLE(GENERATOR(ROWCOUNT => 900))");
        final String first = String.valueOf(engine.executeQuery("SELECT LAST_QUERY_ID()").getRows().get(0).getValue(0));
        assertEquals(900, engine.executeQuery("SELECT * FROM TABLE(RESULT_SCAN('" + first + "'))").getRowCount());
        engine.executeQuery("SELECT REPEAT('y', 1000) AS t FROM TABLE(GENERATOR(ROWCOUNT => 900))");
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT * FROM TABLE(RESULT_SCAN('" + first + "'))");
            }
        });
        assertEquals("Statement " + first + " not found", refused.getMessage());
        assertEquals(first, String.valueOf(
            engine.executeQuery("SELECT LAST_QUERY_ID(1)").getRows().get(0).getValue(0)));
    }

    @Test
    public void eachSessionKeepsItsLatest() {
        final QueryResultCache cache = new QueryResultCache(500, 10);
        cache.beginSessionScope("a");
        final String fromA = cache.cacheResult("SELECT 1", rows(8));
        cache.beginSessionScope("b");
        final String fromB = cache.cacheResult("SELECT 2", rows(8));
        cache.clearSessionScope();
        assertTrue(cache.hasResult(fromA));
        assertTrue(cache.hasResult(fromB));
    }
}
