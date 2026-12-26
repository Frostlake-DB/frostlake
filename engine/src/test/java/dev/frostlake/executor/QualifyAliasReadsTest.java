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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.SqlCharStream;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A QUALIFY predicate is evaluated for every row of the FROM clause, and the select items it may name by their
 * aliases are computed for it. An item it cannot read - neither its words nor those of an item it reads name it -
 * is left to the projection, which computes it for the rows kept alone; an item that holds a subquery, draws from a
 * sequence, calls a function that draws or one a user defined is computed for the predicate as before.
 */
public class QualifyAliasReadsTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads what the engine keeps of its own");
        engine.execute("CREATE TABLE q (id INT, k VARCHAR, src VARIANT)");
        engine.execute("INSERT INTO q SELECT 1, 'a', PARSE_JSON('{\"v\": 10, \"d\": 2}')");
        engine.execute("INSERT INTO q SELECT 2, 'a', PARSE_JSON('{\"v\": 20, \"d\": 0}')");
        engine.execute("INSERT INTO q SELECT 3, 'b', PARSE_JSON('{\"v\": 30, \"d\": 5}')");
        engine.execute("CREATE SEQUENCE q_seq");
        engine.execute("CREATE FUNCTION q_twice(x INT) RETURNS INT AS 'x * 2'");
    }

    /** The aliases of a block's select items its QUALIFY cannot read, in order. */
    private String unread(final String query) {
        final FrostlakeParser parser = new FrostlakeParser(new CommonTokenStream(new FrostlakeLexer(
            SqlCharStream.of(query))));
        final FrostlakeParser.SelectClauseContext block = parser.selectStatement().selectOperand(0).selectClause();
        final Map<String, ParserRuleContext> items = new LinkedHashMap<>();
        for (final FrostlakeParser.SelectItemContext item : block.selectList().selectItem()) {
            if (SelectItemAccessors.isExprItem(item) && SelectItemAccessors.getItemAlias(item) != null) {
                items.put(SelectItemAccessors.getItemAlias(item).toUpperCase(Locale.ROOT),
                    SelectItemAccessors.getItemExpression(item));
            }
        }
        return String.join(",", new TreeSet<String>(QualifyAliasReads.unread(block.qualifyClause().booleanExpr(),
            items, engine.getFunctionRegistry())));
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

    @Test
    public void anItemThePredicateNeverNamesIsLeftToTheProjection() {
        assertEquals("ATTRS,BIG,V", unread("SELECT id, src:v::INT AS v, src AS attrs, id > 1 AS big FROM q"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY id DESC)"));
    }

    @Test
    public void anItemThePredicateNamesIsComputedForIt() {
        assertEquals("ATTRS", unread("SELECT id, src:v::INT AS v, src AS attrs FROM q QUALIFY v > 15"));
        assertEquals("ATTRS", unread("SELECT id, src:v::INT AS v, src AS attrs FROM q"
            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY k ORDER BY v DESC) = 1"));
        assertEquals("", unread("SELECT id, src:v::INT AS \"v\" FROM q QUALIFY \"v\" > 15"));
        assertEquals("", unread("SELECT id, src:v::INT AS v FROM q QUALIFY id IN (SELECT v FROM q)"));
    }

    @Test
    public void anItemAReadItemIsWrittenOverIsComputedToo() {
        assertEquals("OTHER", unread("SELECT src:v::INT AS v, v * 2 AS twice, twice + 1 AS more, id + 1 AS other"
            + " FROM q QUALIFY more > 30"));
    }

    @Test
    public void anItemThatDoesMoreThanAnswerFromItsRowIsComputedAsBefore() {
        assertEquals("", unread("SELECT id, q_seq.NEXTVAL AS n FROM q QUALIFY id > 1"));
        assertEquals("", unread("SELECT id, RANDOM() AS r FROM q QUALIFY id > 1"));
        assertEquals("", unread("SELECT id, q_twice(id) AS t FROM q QUALIFY id > 1"));
        assertEquals("", unread("SELECT id, (SELECT MAX(id) FROM q) AS m FROM q QUALIFY id > 1"));
        assertEquals("", unread("SELECT id, CURRENT_TIMESTAMP() AS at FROM q QUALIFY id > 1"));
        assertEquals("", unread("SELECT id, $q_floor AS floor FROM q QUALIFY id > 1"));
        assertEquals("P", unread("SELECT id, UPPER(k) || '-' || id AS p FROM q QUALIFY id > 1"));
    }

    @Test
    public void theRowsKeptShowEveryItem() {
        assertEquals(Arrays.asList("2|20|{\"d\":0,\"v\":20}|true", "3|30|{\"d\":5,\"v\":30}|true"),
            rows("SELECT id, src:v::INT AS v, TO_JSON(src) AS attrs, id > 1 AS big FROM q"
                + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY id DESC) ORDER BY id"));
        assertEquals(Arrays.asList("2|20|40|41", "3|30|60|61"),
            rows("SELECT id, src:v::INT AS v, v * 2 AS twice, twice + 1 AS more FROM q QUALIFY more > 30"
                + " AND ROW_NUMBER() OVER (ORDER BY id) > 0 ORDER BY id"));
        assertEquals(Arrays.asList("3|30"),
            rows("SELECT id, src:v::INT AS v FROM q QUALIFY ROW_NUMBER() OVER (ORDER BY v DESC) = 1"));
    }

    @Test
    public void anItemThatFaultsFaultsOnlyForARowThatIsKept() {
        // The row whose division faults is dropped by the predicate: nothing reads the item for it.
        assertEquals(Arrays.asList("1|5.000000", "3|6.000000"),
            rows("SELECT id, src:v::INT / src:d::INT AS per FROM q QUALIFY id <> 2"
                + " AND ROW_NUMBER() OVER (ORDER BY id) > 0 ORDER BY id"));
        final String refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT id, src:v::INT / src:d::INT AS per FROM q QUALIFY id > 1"
                    + " AND ROW_NUMBER() OVER (ORDER BY id) > 0");
            }
        }).getMessage();
        assertEquals("Division by zero", refused);
    }
}
