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

package dev.frostlake.query;

import dev.frostlake.ConstructedThrowables;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.ProbedWork;
import dev.frostlake.executor.expressions.ExpressionEvaluatorVisitor;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A select-list alias that reads a lateral item's own output — {@code f.value::VARCHAR AS v} beside
 * {@code LATERAL FLATTEN(…) f} — cannot be computed from the rows to the item's left. It is found so for the first
 * of them and not tried again for each: the names no relation answers, and the exceptions raised for them, are
 * as many for 120 left rows as for 40. An alias the item's function reads is still computed for each row, one
 * whose value fails for a row is still computed for the next, and every answer and refusal is as it was.
 *
 * <p>The engine is the test's own and runs each statement on the test's thread, which is the thread counted.
 */
public class LateralOwnOutputAliasTest {

    private static final int FEW = 40;

    private static final int MANY = 120;

    @TempDir
    private Path scratch;

    private DatabaseEngine engine;

    @BeforeEach
    public void createTheTables() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE lateral_db");
        run("USE DATABASE lateral_db");
        run("CREATE SCHEMA lateral_schema");
        run("USE SCHEMA lateral_schema");
        for (final int rows : new int[] {FEW, MANY}) {
            run("CREATE TABLE held_" + rows + " AS SELECT SEQ4() AS id,"
                + " ARRAY_CONSTRUCT(SEQ4(), SEQ4() + 1000, 'x' || SEQ4()) AS arr,"
                + " IFF(MOD(SEQ4(), 3) = 0, 'abc', TO_VARCHAR(SEQ4())) AS txt, MOD(SEQ4(), 2) = 0 AS flag"
                + " FROM TABLE(GENERATOR(ROWCOUNT => " + rows + "))");
        }
        run("CREATE TABLE valued AS SELECT SEQ4() AS id, 'left-' || SEQ4() AS value, ARRAY_CONSTRUCT(1, 2) AS arr"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 3))");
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

    /** The names no relation answered while a statement ran for the second time. */
    private long unanswered(final String sql, final String expected) {
        assertEquals(expected, answer(sql), sql);
        final long before = ExpressionEvaluatorVisitor.unansweredNames();
        assertEquals(expected, answer(sql), sql);
        return ExpressionEvaluatorVisitor.unansweredNames() - before;
    }

    @Test
    public void anAliasOverTheLateralsOutputIsTriedForOneLeftRowNotForEach() {
        final String sql = "SELECT COUNT(*), COUNT(DISTINCT v), MAX(i) FROM (SELECT h.id, f.value::VARCHAR AS v,"
            + " f.index AS i, f.value AS w FROM held_#, TABLE(FLATTEN(arr)) f)";
        final long few = unanswered(sql.replace("held_#", "held_" + FEW + " h"), "[" + 3 * FEW + ", " + 3 * FEW + ", 2]");
        final long many = unanswered(sql.replace("held_#", "held_" + MANY + " h"),
            "[" + 3 * MANY + ", " + 3 * MANY + ", 2]");
        assertEquals(few, many, "the names found unanswered do not grow with the left rows");
        assertTrue(few >= 3, "each of the three aliases is tried, and found unanswered, once: " + few);
    }

    @Test
    public void theExceptionsOfALateralJoinAreAsManyForManyLeftRowsAsForFew() throws Exception {
        assumeTrue(ConstructedThrowables.recorded());
        final String sql = "SELECT v, COUNT(*) AS n FROM (SELECT h.*, f.value::VARCHAR AS v FROM held_# h,"
            + " TABLE(FLATTEN(arr)) f) WHERE flag GROUP BY v ORDER BY n DESC, v LIMIT 1";
        final int[] constructed = new int[2];
        final String[] tables = {"held_" + FEW, "held_" + MANY};
        for (int size = 0; size < tables.length; size++) {
            final String statement = sql.replace("held_#", tables[size]);
            final List<String> thrown = ConstructedThrowables.during(scratch, new ProbedWork() {
                @Override
                public void run() {
                    assertEquals("[0, 1]", answer(statement));
                }
            });
            constructed[size] = thrown.size();
        }
        assertEquals(constructed[0], constructed[1], "the exceptions constructed do not grow with the left rows");
    }

    @Test
    public void anAliasTheFunctionReadsIsComputedForEachRow() {
        assertEquals("[0, [0,0], 0]; [1, [1,2], 3]; [2, [2,4], 6]; [3, [3,6], 9]", answer(
            "SELECT id, ARRAY_CONSTRUCT(id, id * 2) AS pair, SUM(f.value::INT) AS total FROM held_" + FEW
                + ", TABLE(FLATTEN(pair)) f WHERE id < 4 GROUP BY id, pair ORDER BY id"));
        assertEquals("[0, [0,0], [0,0], 0]; [1, [1,2], [1,2], 3]", answer(
            "SELECT id, ARRAY_CONSTRUCT(id, id * 2) AS pair, pair AS again, SUM(f.value::INT) AS total FROM held_"
                + FEW + ", TABLE(FLATTEN(again)) f WHERE id < 2 GROUP BY id, pair, again ORDER BY id"));
    }

    @Test
    public void anAliasWhoseValueFailsForOneRowIsComputedForTheNext() {
        // The first row's text is no number, so its alias is not computed; the rows after it compute theirs.
        assertEquals("[1, 1, 1]; [2, 2, 2]; [4, 4, 4]; [5, 5, 5]", answer(
            "SELECT id, txt::INT AS n, f.value AS v FROM held_" + FEW
                + ", LATERAL FLATTEN(ARRAY_CONSTRUCT(IFF(txt = 'abc', -1, n))) f"
                + " WHERE (txt <> 'abc' OR f.value IS NULL) AND id < 6 ORDER BY id"));
        assertEquals("SQL compilation error: error line 1 at position 91\ninvalid identifier 'N'", refusal(
            "SELECT id, f.value AS v FROM held_" + FEW + ", LATERAL FLATTEN(ARRAY_CONSTRUCT(IFF(txt = 'abc', -1, n))) f"
                + " WHERE txt <> 'abc' OR f.value IS NULL ORDER BY id"));
    }

    @Test
    public void anAliasComputedForSomeRowsOnlyIsReadByTheNextItemForThoseRows() {
        assertEquals("[0, 0, 0]; [0, 1000, 1000]; [0, x0, x0]; [1, 1, 1]; [1, 1, 1]; [1, 1, 1]", answer(
            "SELECT id, IFF(flag, f.value, id) AS c, g.value AS w FROM held_" + FEW + ", LATERAL FLATTEN(arr) f,"
                + " LATERAL FLATTEN(ARRAY_CONSTRUCT(c)) g WHERE id < 2 ORDER BY id, f.index"));
    }

    @Test
    public void aNameThatMeetsAnotherIsReadAsItWas() {
        final String rows = " FROM held_" + FEW + " h, LATERAL FLATTEN(h.arr) f WHERE id < 2 ORDER BY id, f.index";
        assertEquals("[0, 0]; [0, 1000]; [0, x0]; [1, 1]; [1, 1001]; [1, x1]",
            answer("SELECT id AS value, f.value::VARCHAR AS v" + rows));
        assertEquals("[0, 0]; [1000, 1000]; [x0, x0]; [1, 1]; [1001, 1001]; [x1, x1]",
            answer("SELECT f.value AS value, f.value::VARCHAR AS v" + rows));
        assertEquals("[0, 0]; [0, 0]; [0, 0]; [1, 1]; [1, 1]; [1, 1]",
            answer("SELECT id AS \"F.VALUE\", f.value AS v" + rows));
        assertEquals("[0, 1, 1]; [0, 2, 2]; [1, 1, 1]; [1, 2, 2]; [2, 1, 1]; [2, 2, 2]", answer(
            "SELECT valued.id, f.value AS v, f.value::VARCHAR AS w FROM valued, LATERAL FLATTEN(valued.arr) f"
                + " ORDER BY 1, 2"));
    }

    @Test
    public void aNameNothingAnswersIsRefusedAsItWas() {
        final String rows = " FROM held_" + FEW + " h, LATERAL FLATTEN(h.arr) f ORDER BY 1";
        assertEquals("SQL compilation error:\nambiguous column name 'VALUE'",
            refusal("SELECT valued.id, value AS v FROM valued, LATERAL FLATTEN(valued.arr) f ORDER BY 1, 2"));
        assertEquals("SQL compilation error: error line 1 at position 11\ninvalid identifier 'NOSUCH.VALUE'",
            refusal("SELECT id, nosuch.value::VARCHAR AS v, f.value AS w" + rows));
        assertEquals("SQL compilation error: error line 1 at position 11\ninvalid identifier 'MISSING'",
            refusal("SELECT id, missing::VARCHAR AS v, f.value AS w" + rows));
        assertEquals("SQL compilation error: error line 1 at position 11\ninvalid identifier 'F.NOSUCH'",
            refusal("SELECT id, f.nosuch::VARCHAR AS v" + rows));
    }
}
