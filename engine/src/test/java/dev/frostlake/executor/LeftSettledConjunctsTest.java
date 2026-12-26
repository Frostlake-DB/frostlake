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
import dev.frostlake.ExecutionResult;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A WHERE condition on the relation to a table function's left is tested before the function is called, so every
 * row the function hands on has passed it; the WHERE that follows reads it as settled and evaluates, for each
 * flattened row, the conditions that are left. The count below is the conditions read so, a row at a time. Only a
 * top-level condition the filter took is read so; one under an OR, one that reads a select alias, a query, or a
 * name a later relation carries too is evaluated for every row. What the conditions left answer, set aside or raise is what they did.
 *
 * <p>The engine is the test's own and runs each statement on the test's thread, which is the thread counted.
 */
public class LeftSettledConjunctsTest {

    private static final int ROWS = 40;

    private DatabaseEngine engine;

    @BeforeEach
    public void createTheTables() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE settled_db");
        run("USE DATABASE settled_db");
        run("CREATE SCHEMA settled_schema");
        run("USE SCHEMA settled_schema");
        run("CREATE TABLE held AS SELECT SEQ4() AS id, ARRAY_CONSTRUCT(SEQ4(), 'x' || SEQ4()) AS arr,"
            + " OBJECT_CONSTRUCT('k', ARRAY_CONSTRUCT(SEQ4(), SEQ4() + 1)) AS obj, MOD(SEQ4(), 4) AS n,"
            + " IFF(MOD(SEQ4(), 5) = 0, 'bad', '[7]') AS txt, IFF(MOD(SEQ4(), 3) = 0, NULL, SEQ4()) AS nul"
            + " FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
        run("CREATE TABLE other AS SELECT SEQ4() AS id, SEQ4() * 10 AS n FROM TABLE(GENERATOR(ROWCOUNT => 6))");
    }

    @AfterEach
    public void shutTheEngineDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private String answer(final String sql) {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            text.append(text.length() == 0 ? "" : "; ").append(row.getValues());
        }
        return text.toString();
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }, sql).getMessage();
    }

    /** The conditions a statement's WHERE read as settled, a row at a time, while it answered. */
    private long settled(final String sql, final String expected) {
        final long before = LeftSettledConjuncts.readAsSettled();
        assertEquals(expected, answer(sql), sql);
        return LeftSettledConjuncts.readAsSettled() - before;
    }

    @Test
    public void aConditionTestedBeforeTheFunctionIsNotEvaluatedForEachFlattenedRow() {
        // Twenty left rows pass, each flattened to two rows: three of the four conditions are settled for each.
        assertEquals(3 * 40, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE h.n > 0 AND h.id >= 0 AND f.index = 0 AND h.n < 3", "[20]"));
        assertEquals(20, settled("SELECT MIN(f.seq), MAX(f.seq), COUNT(*) FROM held h, TABLE(FLATTEN(h.arr)) f"
            + " WHERE h.n = 1", "[1, 10, 20]"));
        // Each function's filter takes what reads the relations to its own left.
        assertEquals(48, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f,"
            + " LATERAL FLATTEN(INPUT => h.obj:k) g WHERE h.n = 1 AND f.index = 0 AND g.index = 1 AND h.id < 30", "[8]"));
        assertEquals(16, settled("SELECT COUNT(*) FROM held h JOIN other o ON o.id = h.id,"
            + " LATERAL FLATTEN(INPUT => h.arr) f WHERE o.n > 0 AND h.n > 0 AND f.index = 1", "[4]"));
    }

    @Test
    public void aWhereWhoseEveryConditionIsSettledStillFiltersAndReportsItself() {
        assertEquals(20, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE h.n = 1 AND h.id < 20", "[10]"));
        final String plan = answer("EXPLAIN USING TEXT SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE h.n = 1 AND h.id < 20");
        assertTrue(plan.contains("->Filter  (H.N = 1) AND (H.ID < 20)"), plan);
        assertTrue(plan.contains("->Flatten"), plan);
    }

    @Test
    public void aConditionThatIsNoTopLevelOneOfTheLeftAloneIsEvaluatedForEachRow() {
        // Under an OR with a condition on the function's row; the condition beside it is settled.
        assertEquals(40, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE (h.n > 0 OR f.index = 0) AND h.id < 20", "[35]"));
        // A conjunction in parentheses is one condition, taken whole.
        assertEquals(30, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE (h.n > 0 AND h.id < 20) AND f.index = 0", "[15]"));
        // A select alias read by the WHERE is computed for each row with the whole predicate.
        assertEquals(0, settled("SELECT h.n + 1 AS m, COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE m > 2 AND h.id < 20 AND f.index = 0 GROUP BY m ORDER BY m", "[3, 5]; [4, 5]"));
        // A condition holding a query decides which rows are flattened, and is evaluated again by the WHERE.
        assertEquals(0, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE EXISTS (SELECT 1 FROM other o WHERE o.id = h.id) AND f.index = 0", "[6]"));
        // A RIGHT join takes no lateral relation on its left.
        final String refused = "SQL compilation error:\nLateral View cannot be on the left side of join";
        assertEquals(refused, refusal("SELECT COUNT(*), COUNT(h.id) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " RIGHT JOIN other o ON o.id = h.id + 3 WHERE h.n > 0"));
        assertEquals(refused, refusal("SELECT COUNT(*), COUNT(h.id) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " RIGHT JOIN other o ON o.id = h.id + 3 WHERE o.n >= 0"));
    }

    @Test
    public void aNameALaterRelationCarriesTooIsRefusedAsBefore() {
        assertEquals("SQL compilation error:\nambiguous column name 'N'", refusal("SELECT COUNT(*) FROM held h,"
            + " LATERAL FLATTEN(INPUT => h.arr) f JOIN other o ON o.id = h.id WHERE n > 0 AND f.index = 0"));
        assertEquals(12, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f JOIN other o"
            + " ON o.id = h.id WHERE h.n >= 0 AND f.index = 0 AND o.n >= 0", "[6]"));
    }

    @Test
    public void aFaultOfAConditionOnTheFunctionsRowIsRaisedOrSetAsideAsBefore() {
        // The second element of each array is no number: its condition raises, with a settled condition before
        // it and after it, unless a condition beside it is FALSE for the row and decides.
        assertEquals("Numeric value 'x1' is not recognized", refusal("SELECT COUNT(*) FROM held h,"
            + " LATERAL FLATTEN(INPUT => h.arr) f WHERE h.n > 0 AND f.value::NUMBER >= 0 AND h.id < 100"));
        assertEquals("Numeric value 'x1' is not recognized", refusal("SELECT COUNT(*) FROM held h,"
            + " LATERAL FLATTEN(INPUT => h.arr) f WHERE f.value::NUMBER >= 0 AND h.n > 0 AND h.id < 100"));
        assertEquals(120, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE h.n > 0 AND f.value::NUMBER >= 0 AND f.index = 5 AND h.id < 100", "[0]"));
        assertEquals(60, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE f.index = 5 AND h.n > 0 AND f.value::NUMBER >= 0", "[0]"));
        assertEquals(60, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE h.n > 0 AND f.index = 0 AND f.value::NUMBER >= 0", "[30]"));
        // A fault of a condition on the left relation is raised before any row is flattened, as before.
        assertEquals("Division by zero", refusal("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE 1 / h.n > 0 AND f.index = 0"));
    }

    @Test
    public void aConditionThatIsNullForALeftRowKeepsTheRowOut() {
        // nul is NULL for every third row; the others pass above 10.
        assertEquals(38, settled("SELECT COUNT(*), COUNT(f.value) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE h.nul > 10 AND f.index = 0", "[19, 19]"));
        assertEquals(28, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.arr) f"
            + " WHERE h.nul IS NULL AND f.index = 1", "[14]"));
    }

    @Test
    public void aLeftRowKeptWithNoElementIsJudgedAsBefore() {
        // OUTER => TRUE keeps a left row whose input holds nothing, with a NULL row of the function's.
        assertEquals(12, settled("SELECT h.id, f.seq, f.value FROM held h,"
            + " LATERAL FLATTEN(INPUT => TRY_PARSE_JSON(h.txt), OUTER => TRUE) f"
            + " WHERE h.id < 12 AND f.value IS NULL AND h.n < 2", "[0, 1, null]; [5, 4, null]"));
        assertEquals(8, settled("SELECT h.id, f.index, f.value FROM held h,"
            + " LATERAL FLATTEN(INPUT => h.obj:nosuch, OUTER => TRUE) f WHERE h.n = 3 AND h.id < 16 AND f.index IS NULL",
            "[3, null, null]; [7, null, null]; [11, null, null]; [15, null, null]"));
        assertEquals(8, settled("SELECT COUNT(*) FROM held h, LATERAL FLATTEN(INPUT => h.obj:nosuch, OUTER => TRUE) f"
            + " WHERE h.n = 3 AND h.id < 16 AND f.index = 0", "[0]"));
        // A table function joined with an ON, LEFT or not, is refused before any row.
        assertEquals("Unsupported feature 'lateral table function called with OUTER JOIN syntax or a join predicate"
            + " (ON clause)'.", refusal("SELECT h.id, f.value FROM held h LEFT JOIN LATERAL FLATTEN(INPUT => h.arr) f"
            + " ON TRUE WHERE h.n = 1"));
        // A LEFT JOIN LATERAL of a query with an ON keeps its unpaired left rows; no filter stands before a query.
        assertEquals(0, settled("SELECT h.id, g.x FROM held h LEFT JOIN LATERAL (SELECT o.n AS x FROM other o"
            + " WHERE o.id = h.id) g ON TRUE WHERE h.n = 1 AND h.id < 10", "[1, 10]; [5, 50]; [9, null]"));
        assertEquals(0, settled("SELECT h.id, g.x FROM held h LEFT JOIN LATERAL (SELECT o.n AS x FROM other o"
            + " WHERE o.id = h.id) g ON TRUE WHERE h.n = 1 AND h.id < 10 AND g.x IS NULL", "[9, null]"));
    }
}
