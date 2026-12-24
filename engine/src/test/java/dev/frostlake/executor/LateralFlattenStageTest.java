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

import dev.frostlake.ConstructedThrowables;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.ProbedWork;
import dev.frostlake.functions.table.FlattenCall;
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
 * A FLATTEN called for each row of the relation to its left does once what belongs to the statement: the item is
 * planned for the first row it is called for, the rows' names are laid out once, and each row after it costs its
 * INPUT's value and the function's rows. The counts below are as many for 120 left rows as for 40, a row the
 * WHERE refuses by a condition on the left relation is not flattened at all, and every answer and refusal is as
 * it is where each row is planned.
 *
 * <p>The engine is the test's own and runs each statement on the test's thread, which is the thread counted.
 */
public class LateralFlattenStageTest {

    private static final int FEW = 40;

    private static final int MANY = 120;

    @TempDir
    private Path scratch;

    private DatabaseEngine engine;

    @BeforeEach
    public void createTheTables() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE stage_db");
        run("USE DATABASE stage_db");
        run("CREATE SCHEMA stage_schema");
        run("USE SCHEMA stage_schema");
        for (final int rows : new int[] {FEW, MANY}) {
            run("CREATE TABLE held_" + rows + " AS SELECT SEQ4() AS id,"
                + " ARRAY_CONSTRUCT(SEQ4(), 'x' || SEQ4()) AS arr,"
                + " OBJECT_CONSTRUCT('k', ARRAY_CONSTRUCT(SEQ4(), SEQ4() + 1), 'm', 'v') AS obj,"
                + " MOD(SEQ4(), 4) AS n, IFF(MOD(SEQ4(), 5) = 0, 'bad', '[7]') AS txt"
                + " FROM TABLE(GENERATOR(ROWCOUNT => " + rows + "))");
        }
        run("CREATE TABLE other AS SELECT SEQ4() AS id, SEQ4() * 10 AS n FROM TABLE(GENERATOR(ROWCOUNT => 6))");
        run("CREATE TABLE typed (id NUMBER, sa ARRAY(NUMBER), sm MAP(VARCHAR, NUMBER))");
        run("INSERT INTO typed SELECT 1, [1, 2, 10]::ARRAY(NUMBER), {'a': 1, 'b': 2}::MAP(VARCHAR, NUMBER)");
        run("INSERT INTO typed SELECT 2, [3]::ARRAY(NUMBER), {'c': 3}::MAP(VARCHAR, NUMBER)");
        run("INSERT INTO typed SELECT 3, [4, 5]::ARRAY(NUMBER), {}::MAP(VARCHAR, NUMBER)");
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

    /**
     * What a statement's second run counted: the lateral items planned for a row, the layouts of left rows worked
     * out, the inputs FLATTEN answered, the rows it answered and the PATH texts it built anew.
     */
    private String counted(final String sql, final String expected) {
        assertEquals(expected, answer(sql), sql);
        final long planned = LateralFlatten.referencesPlanned();
        final long layouts = LeftRowLayout.laidOut();
        final long inputs = FlattenCall.inputsAnswered();
        final long rows = FlattenCall.rowsAnswered();
        final long paths = FlattenCall.pathsBuilt();
        assertEquals(expected, answer(sql), sql);
        return "planned " + (LateralFlatten.referencesPlanned() - planned) + ", layouts "
            + (LeftRowLayout.laidOut() - layouts) + ", inputs " + (FlattenCall.inputsAnswered() - inputs) + ", rows "
            + (FlattenCall.rowsAnswered() - rows) + ", paths " + (FlattenCall.pathsBuilt() - paths);
    }

    @Test
    public void theItemIsPlannedForOneLeftRowNotForEach() {
        final String sql = "SELECT COUNT(*), SUM(f.index), MAX(f.seq), MIN(f.path), MAX(f.path)"
            + " FROM held_# h, TABLE(FLATTEN(h.arr)) f";
        assertEquals("planned 1, layouts 1, inputs " + FEW + ", rows " + 2 * FEW + ", paths 0",
            counted(sql.replace("#", "" + FEW), "[" + 2 * FEW + ", " + FEW + ", " + FEW + ", [0], [1]]"));
        assertEquals("planned 1, layouts 1, inputs " + MANY + ", rows " + 2 * MANY + ", paths 0",
            counted(sql.replace("#", "" + MANY), "[" + 2 * MANY + ", " + MANY + ", " + MANY + ", [0], [1]]"));
    }

    @Test
    public void everySpellingOfAPlainCallIsPlannedOnce() {
        final String[] calls = {
            "TABLE(FLATTEN(h.arr))", "TABLE(FLATTEN(arr))", "TABLE(FLATTEN(INPUT => h.arr))", "LATERAL FLATTEN(h.arr)",
            "LATERAL FLATTEN(INPUT => H.ARR)", "TABLE(FLATTEN(h.arr, OUTER => TRUE))",
            "LATERAL FLATTEN(INPUT => h.arr, OUTER => TRUE, MODE => 'ARRAY')", "LATERAL FLATTEN(mode => 'both', input => arr)",
            "TABLE(FLATTEN(h.arr, '', FALSE, FALSE, 'BOTH'))", "LATERAL FLATTEN(INPUT => h.obj:k)",
            "LATERAL FLATTEN(INPUT => h.obj, PATH => 'k')", "TABLE(FLATTEN(h.obj['k']))",
        };
        for (final String call : calls) {
            final String sql = "SELECT COUNT(*), SUM(f.index), MAX(f.seq) FROM held_" + MANY + " h, " + call + " f";
            assertEquals("planned 1, layouts 1, inputs " + MANY + ", rows " + 2 * MANY + ", paths "
                    + (call.contains("PATH") ? 2 * MANY : 0),
                counted(sql, "[" + 2 * MANY + ", " + MANY + ", " + MANY + "]"), call);
        }
    }

    @Test
    public void aRecursiveWalkAndAnObjectsMembersBuildTheirPaths() {
        assertEquals("planned 1, layouts 1, inputs " + FEW + ", rows " + 4 * FEW + ", paths " + 4 * FEW,
            counted("SELECT COUNT(*), MIN(f.path), MAX(f.path), MAX(f.key) FROM held_" + FEW
                + " h, LATERAL FLATTEN(INPUT => h.obj, RECURSIVE => TRUE) f", "[" + 4 * FEW + ", k, m, m]"));
    }

    @Test
    public void aCallThatIsNotPlainIsPlannedForEachRow() {
        // An INPUT that calls a function, an argument that is no literal, an INPUT read through a select alias and
        // a structured INPUT, whose elements and keys take its types: each row is planned, as before.
        assertEquals("planned " + FEW + ", layouts 1, inputs " + FEW + ", rows " + 4 * FEW / 5 + ", paths 0",
            counted("SELECT COUNT(*), SUM(f.value) FROM held_" + FEW
                + " h, LATERAL FLATTEN(INPUT => TRY_PARSE_JSON(h.txt)) f", "[" + 4 * FEW / 5 + ", 224.0]"));
        assertEquals("planned " + FEW + ", layouts 1, inputs " + FEW + ", rows " + 2 * FEW + ", paths 0",
            counted("SELECT COUNT(*) FROM held_" + FEW + " h, LATERAL FLATTEN(INPUT => h.arr, OUTER => 1 = 1) f",
                "[" + 2 * FEW + "]"));
        assertEquals("planned " + FEW + ", layouts 1, inputs " + FEW + ", rows " + 2 * FEW + ", paths 0",
            counted("SELECT h.obj:k AS both, COUNT(*) OVER () FROM held_" + FEW
                + " h, LATERAL FLATTEN(INPUT => both) f QUALIFY h.id = 0 AND f.index = 1", "[[0,1], " + 2 * FEW + "]"));
        assertEquals("planned 3, layouts 1, inputs 3, rows 6, paths 0",
            counted("SELECT t.id, f.value, SYSTEM$TYPEOF(f.value) FROM typed t, LATERAL FLATTEN(INPUT => t.sa) f"
                + " ORDER BY t.id, f.index", "[1, 1, NUMBER(38,0)[SB16]]; [1, 2, NUMBER(38,0)[SB16]];"
                + " [1, 10, NUMBER(38,0)[SB16]]; [2, 3, NUMBER(38,0)[SB16]]; [3, 4, NUMBER(38,0)[SB16]];"
                + " [3, 5, NUMBER(38,0)[SB16]]"));
        assertEquals("planned 3, layouts 1, inputs 3, rows 3, paths 3",
            counted("SELECT t.id, f.key, f.value FROM typed t, TABLE(FLATTEN(t.sm)) f ORDER BY t.id, f.key",
                "[1, a, 1]; [1, b, 2]; [2, c, 3]"));
    }

    @Test
    public void aCallReadingTheRowAroundItsQueryIsPlannedForEachRow() {
        // The INPUT is the enclosing row's, not the left row's: every run of the subquery plans each of its rows.
        assertEquals("[4]; [5]", answer("SELECT h.id FROM held_" + FEW + " h WHERE h.n NOT IN (SELECT f.value FROM other o,"
            + " TABLE(FLATTEN(INPUT => h.arr)) f WHERE f.index = 0 AND o.id < 2) AND h.id < 6"));
        final long planned = LateralFlatten.referencesPlanned();
        final long inputs = FlattenCall.inputsAnswered();
        assertEquals("[4]; [5]", answer("SELECT h.id FROM held_" + FEW + " h WHERE h.n NOT IN (SELECT f.value FROM other o,"
            + " TABLE(FLATTEN(INPUT => h.arr)) f WHERE f.index = 0 AND o.id < 2) AND h.id < 6"));
        assertEquals(FlattenCall.inputsAnswered() - inputs, LateralFlatten.referencesPlanned() - planned);
    }

    @Test
    public void aRowTheWhereRefusesOnItsLeftIsNotFlattened() {
        assertEquals("planned 0, layouts 0, inputs 0, rows 0, paths 0",
            counted("SELECT COUNT(*) FROM held_" + MANY + " h, TABLE(FLATTEN(h.arr)) f WHERE h.n = 9 AND f.index = 0",
                "[0]"));
        // The rows that pass are numbered as the function's input records, from 1 and without a gap.
        assertEquals("planned 1, layouts 1, inputs " + MANY / 4 + ", rows " + MANY / 2 + ", paths 0",
            counted("SELECT MIN(f.seq), MAX(f.seq), COUNT(DISTINCT f.seq), COUNT(*) FROM held_" + MANY
                + " h, TABLE(FLATTEN(h.arr)) f WHERE h.n = 1",
                "[1, " + MANY / 4 + ", " + MANY / 4 + ", " + MANY / 2 + "]"));
        // What the function would raise for a refused row is not raised: the row never reaches it.
        assertEquals("[" + 4 * FEW / 5 + ", 224.0]", answer("SELECT COUNT(*), SUM(f.value) FROM held_" + FEW
            + " h, LATERAL FLATTEN(INPUT => PARSE_JSON(h.txt)) f WHERE h.txt != 'bad'"));
        assertEquals("Error parsing JSON: unknown keyword \"bad\", pos 4", refusal("SELECT COUNT(*), SUM(f.value) FROM held_"
            + FEW + " h, LATERAL FLATTEN(INPUT => PARSE_JSON(h.txt)) f"));
    }

    @Test
    public void theRowsOfASettledCallAreThoseOfAPlannedOne() {
        assertEquals("[7, 2, null, [1], 1, x7, [7,\"x7\"]]; [7, 2, null, [0], 0, 7, [7,\"x7\"]]",
            answer("SELECT h.id, f.* FROM held_" + FEW + " h, LATERAL FLATTEN(INPUT => h.arr) f"
                + " WHERE h.id IN (3, 7) AND f.seq = 2 ORDER BY f.index DESC"));
        assertEquals("[0, 1, null, null, null, null, null]; [5, 2, null, null, null, null, null]",
            answer("SELECT h.id, f.* FROM held_" + FEW + " h, LATERAL FLATTEN(INPUT => h.obj:nosuch, OUTER => TRUE) f"
                + " WHERE h.id IN (0, 5)"));
        assertEquals("[2, x2]; [6, x6]", answer("SELECT x.id, f.value FROM (SELECT id, arr, n FROM held_" + FEW
            + " WHERE n = 2) x, TABLE(FLATTEN(x.arr)) f WHERE x.id < 8 AND f.index = 1"));
        assertEquals("[1, 1, k, 2]; [2, 2, k, 3]", answer("WITH c AS (SELECT h.id, f.seq, f.key, f.value FROM held_"
            + FEW + " h, LATERAL FLATTEN(INPUT => h.obj) f WHERE h.id BETWEEN 1 AND 2)"
            + " SELECT c.id, c.seq, c.key, g.value FROM c, LATERAL FLATTEN(INPUT => c.value) g WHERE g.index = 1"));
    }

    @Test
    public void twoLeftRelationsAreReadByTheirOwnNames() {
        assertEquals("planned 1, layouts 1, inputs 5, rows 10, paths 0",
            counted("SELECT COUNT(*), SUM(f.index), MIN(o.n), MAX(h.id) FROM held_" + FEW + " h JOIN other o ON o.id = h.id,"
                + " LATERAL FLATTEN(INPUT => h.arr) f WHERE o.n > 0", "[10, 5, 10, 5]"));
        assertEquals("SQL compilation error:\nambiguous column name 'N'", refusal("SELECT COUNT(*) FROM held_" + FEW
            + " h, LATERAL FLATTEN(INPUT => h.arr) f JOIN other o ON o.id = h.id WHERE n > 0 AND f.index = 0"));
    }

    @Test
    public void aRefusalOfTheCallIsRaisedAsBefore() {
        assertEquals("SQL compilation error:\nBad flattening mode 'nope' (not 'BOTH', 'ARRAY', or 'OBJECT')",
            refusal("SELECT COUNT(*) FROM held_" + FEW + " h, LATERAL FLATTEN(INPUT => h.arr, MODE => 'nope') f"));
        assertEquals("Unsupported feature 'lateral table function called with OUTER JOIN syntax or a join predicate"
            + " (ON clause)'.", refusal("SELECT h.id, f.value FROM held_" + FEW
            + " h LEFT JOIN LATERAL FLATTEN(INPUT => h.arr) f ON TRUE WHERE h.n = 1"));
    }

    @Test
    public void theExceptionsOfAFlattenAreAsManyForManyLeftRowsAsForFew() throws Exception {
        assumeTrue(ConstructedThrowables.recorded());
        final String sql = "SELECT f.value::VARCHAR AS v, COUNT(*) AS c FROM held_# h, TABLE(FLATTEN(h.arr)) f"
            + " WHERE h.n > 0 AND f.index = 1 GROUP BY v ORDER BY v LIMIT 1";
        final int[] constructed = new int[2];
        final String[] tables = {"held_" + FEW, "held_" + MANY};
        for (int size = 0; size < tables.length; size++) {
            final String statement = sql.replace("held_#", tables[size]);
            final List<String> thrown = ConstructedThrowables.during(scratch, new ProbedWork() {
                @Override
                public void run() {
                    assertEquals("[x1, 1]", answer(statement));
                }
            });
            constructed[size] = thrown.size();
        }
        assertEquals(constructed[0], constructed[1], "the exceptions constructed do not grow with the left rows");
    }
}
