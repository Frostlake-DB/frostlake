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

package dev.frostlake.functions;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.functions.scalar.ArrayFunctionHelper;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ARRAY_UNION_AGG(array) — Snowflake's MULTISET union (live-verified): each element keeps the
 * MAXIMUM multiplicity it has in any single input array ({@code [2,2,2] UNION [2,2]} is
 * {@code [2,2,2]}, and a lone {@code [5,5]} keeps both fives). Element order is not guaranteed by
 * Snowflake, so assertions compare sorted numeric elements.
 */
public class ArrayUnionAggTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE arr_t (g INTEGER, a ARRAY)");
        engine.execute("INSERT INTO arr_t SELECT 1, ARRAY_CONSTRUCT(1, 2, 3)");
        engine.execute("INSERT INTO arr_t SELECT 1, ARRAY_CONSTRUCT(3, 4)");   // overlaps 3
        engine.execute("INSERT INTO arr_t VALUES (1, NULL)");                    // contributes nothing
        engine.execute("INSERT INTO arr_t SELECT 2, ARRAY_CONSTRUCT(5, 5)");   // dup within one array
    }

    private List<Double> sortedElems(final Object arrayResult) {
        final ArrayNode node = ArrayFunctionHelper.parseArray(arrayResult);
        final List<Double> out = new ArrayList<>();
        for (final JsonNode el : node) {
            out.add(el.doubleValue());
        }
        Collections.sort(out);
        return out;
    }

    @Test
    public void unionsAcrossRowsWithDedup() {
        final ResultSet rs = engine.executeQuery(
            "SELECT g, ARRAY_UNION_AGG(a) FROM arr_t GROUP BY g ORDER BY g");
        assertEquals(2, rs.getRowCount());
        // g = 1: union of [1,2,3] and [3,4] with the NULL row ignored → {1,2,3,4}
        assertEquals(List.of(1.0, 2.0, 3.0, 4.0), sortedElems(rs.getRows().get(0).getValue(1)));
        // g = 2: [5,5] keeps its multiplicity (live-verified multiset union)
        assertEquals(List.of(5.0, 5.0), sortedElems(rs.getRows().get(1).getValue(1)));
    }

    @Test
    public void multisetUnionKeepsMaxMultiplicity() {
        engine.execute("CREATE TABLE arr_m (a ARRAY)");
        engine.execute("INSERT INTO arr_m SELECT ARRAY_CONSTRUCT(2, 2, 2)");
        engine.execute("INSERT INTO arr_m SELECT ARRAY_CONSTRUCT(2, 2)");
        final Object result = engine.executeQuery(
            "SELECT ARRAY_UNION_AGG(a) FROM arr_m").getRows().get(0).getValue(0);
        assertEquals(List.of(2.0, 2.0, 2.0), sortedElems(result),
            "the max multiplicity across input arrays wins (live-verified)");
    }

    @Test
    public void allNullGroupYieldsEmptyArray() {
        engine.execute("CREATE TABLE arr_n (g INTEGER, a ARRAY)");
        engine.execute("INSERT INTO arr_n VALUES (7, NULL), (7, NULL)");
        final Object result = engine.executeQuery(
            "SELECT ARRAY_UNION_AGG(a) FROM arr_n GROUP BY g").getRows().get(0).getValue(0);
        assertEquals("[]", result.toString());
    }

    /** A call of the wrong number of arguments is counted with its echo. */
    @Test
    public void argumentsAreCounted() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [ARRAY_UNION_AGG()], expected 1, got 0",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_UNION_AGG()"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [ARRAY_UNION_AGG([1], [2])] expected 1, got 2",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_UNION_AGG([1], [2])"));
    }

    /** The argument is an array: a value typed as anything else is refused by its type, a NULL contributes nothing. */
    @Test
    public void anArgumentThatIsNoArrayIsRefusedByItsType() {
        final String refused = "SQL compilation error: error line 1 at position 7\n"
            + "Invalid argument types for function 'ARRAY_UNION_AGG': (";
        engine.execute("CREATE TABLE aua_n (n INT)");
        final String[][] cells = {
            {"SELECT ARRAY_UNION_AGG(1)", "NUMBER(1,0))"},
            {"SELECT ARRAY_UNION_AGG('a')", "VARCHAR(1))"},
            {"SELECT ARRAY_UNION_AGG(TRUE)", "BOOLEAN)"},
            {"SELECT ARRAY_UNION_AGG('2024-01-01'::DATE)", "DATE)"},
            {"SELECT ARRAY_UNION_AGG(OBJECT_CONSTRUCT('a', 1))", "OBJECT)"},
            {"SELECT ARRAY_UNION_AGG(n) FROM aua_n", "NUMBER(38,0))"},
            {"SELECT ARRAY_UNION_AGG(n) OVER () FROM aua_n", "NUMBER(38,0))"},
        };
        for (final String[] cell : cells) {
            assertEquals(refused + cell[1], StatementAnswers.refusalOf(engine, cell[0]), cell[0]);
        }
        assertEquals("[[], [1], [1,2]]", StatementAnswers.firstRowOf(engine, "SELECT ARRAY_UNION_AGG(NULL), "
            + "ARRAY_UNION_AGG(PARSE_JSON('[1]')), ARRAY_UNION_AGG([1, 2])").toString());
    }
}
