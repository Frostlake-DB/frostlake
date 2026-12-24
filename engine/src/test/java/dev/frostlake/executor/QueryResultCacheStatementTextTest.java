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

import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.NumericType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The results kept for RESULT_SCAN hold their statement's text no further than the query history holds one: the
 * first hundred thousand characters. A session keeps hundreds of results, and each held its statement whole, so a
 * client that sent long statements - an INSERT of a thousand rows written out - had every megabyte of them kept
 * beside results of one row.
 */
public class QueryResultCacheStatementTextTest {

    private static ResultSet oneRow() {
        final List<ResultSetColumn> columns = new ArrayList<>();
        columns.add(new ResultSetColumn("number of rows inserted", NumericType.INTEGER));
        final List<Row> rows = new ArrayList<>();
        rows.add(new Row(Arrays.<Object>asList(Long.valueOf(1000L))));
        return new ResultSet(columns, rows);
    }

    private static String insertOf(final int characters) {
        final StringBuilder sql = new StringBuilder("INSERT INTO t VALUES ");
        int row = 0;
        while (sql.length() < characters) {
            sql.append(row == 0 ? "" : ", ").append("(").append(row++).append(", 'a value of some length')");
        }
        return sql.toString();
    }

    @Test
    public void aResultIsHeldUnderTheBeginningOfALongStatement() {
        final QueryResultCache cache = new QueryResultCache(10);
        final String statement = insertOf(1_000_000);
        final ResultSet result = oneRow();
        final String id = cache.cacheResult(statement, result);
        assertEquals(statement.substring(0, 100_000), cache.getSql(id));
        assertSame(result, cache.getResult(id), "the result itself is the statement's");
        assertEquals(id, cache.getLastQueryId());
    }

    @Test
    public void aStatementWithinTheBoundIsHeldAsWritten() {
        final QueryResultCache cache = new QueryResultCache(10);
        final String statement = insertOf(99_000).substring(0, 99_000);
        assertSame(statement, cache.getSql(cache.cacheResult(statement, oneRow())));
    }

    @Test
    public void whatASessionsResultsHoldOfTheirStatementsIsBounded() {
        final QueryResultCache cache = new QueryResultCache(50);
        final String statement = insertOf(600_000);
        long held = 0L;
        final List<String> ids = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            ids.add(cache.cacheResult(statement + " /* " + i + " */", oneRow()));
        }
        for (final String id : ids) {
            held += cache.getSql(id).length();
        }
        assertEquals(50L * 100_000L, held, "fifty results hold fifty times the bound, not fifty statements");
    }
}
