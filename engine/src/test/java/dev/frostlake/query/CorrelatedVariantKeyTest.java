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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.executor.operators.WhereOperator;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A subquery correlated by an equality with a VARIANT on a side is answered from the inner rows' keys, computed once
 * for the statement, where every key holds a plain string or an exact number: the filters read each relation's rows
 * once and not once for every outer row. Where a key holds anything else, the subquery runs for each outer row, and
 * the answer is the comparison's own.
 */
public class CorrelatedVariantKeyTest extends BaseDatabaseTest {

    private static final int ROWS = 200;

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE o AS SELECT SEQ4() AS id, 'k' || SEQ4() AS t, TO_VARIANT('k' || SEQ4()) AS v,"
            + " SEQ4() AS n, TO_VARIANT(SEQ4()) AS w FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
        engine.execute("CREATE TABLE i AS SELECT SEQ4() AS id, 'k' || (SEQ4() * 2) AS t, TO_VARIANT('k' || (SEQ4() * 2)) AS v,"
            + " SEQ4() * 2 AS n, PARSE_JSON((SEQ4() * 2) || '.0') AS w FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
    }

    private String answer(final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValues());
    }

    private void assertReadOnce(final String expected, final String sql) {
        final long before = WhereOperator.rowsEvaluated();
        assertEquals(expected, answer(sql), sql);
        final long evaluated = WhereOperator.rowsEvaluated() - before;
        if (!isLiveSnowflake()) {
            assertTrue(evaluated <= 4L * ROWS, evaluated + " rows filtered by " + sql);
        }
    }

    @Test
    public void aStringOrANumberInAVariantIsAKey() {
        final String[] keys = {"i.v = o.v", "i.v = o.t", "i.t = o.v", "o.v = i.v", "i.w = o.w", "i.w = o.n", "i.n = o.w"};
        for (final String key : keys) {
            assertReadOnce("[100]", "SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE " + key + ")");
            assertReadOnce("[100]", "SELECT COUNT(*) FROM o WHERE NOT EXISTS (SELECT 1 FROM i WHERE " + key + ")");
            assertReadOnce("[4950]", "SELECT SUM(x) FROM (SELECT (SELECT MAX(i.id) FROM i WHERE " + key + ") AS x FROM o)");
            assertReadOnce("[100]", "SELECT COUNT(*) FROM o WHERE o.n IN (SELECT i.n FROM i WHERE " + key + ")");
        }
    }

    @Test
    public void aKeyOfAnotherKindIsComparedForEachRow() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the engine's own comparisons");
        engine.execute("CREATE TABLE m (id INT, v VARIANT)");
        engine.execute("INSERT INTO m SELECT 1, TO_VARIANT('5') UNION ALL SELECT 2, TO_VARIANT(5)"
            + " UNION ALL SELECT 3, TO_VARIANT(5::FLOAT) UNION ALL SELECT 4, PARSE_JSON('[5]')"
            + " UNION ALL SELECT 5, PARSE_JSON('null') UNION ALL SELECT 6, NULL UNION ALL SELECT 7, TO_VARIANT(TRUE)");
        assertEquals("[2,3]", String.valueOf(engine.executeQuery("SELECT ARRAY_AGG(a.id) WITHIN GROUP (ORDER BY a.id)"
            + " FROM m a WHERE EXISTS (SELECT 1 FROM m b WHERE b.v = a.v AND b.id <> a.id)").getRows().get(0).getValue(0)));
    }

    @Test
    public void aDateAVariantHoldsIsNoMemberAmongTexts() {
        engine.execute("CREATE TABLE dated (id INT, v VARIANT)");
        engine.execute("INSERT INTO dated SELECT 1, TO_VARIANT('2026-01-05'::DATE)");
        engine.execute("CREATE TABLE named (id INT, name VARCHAR)");
        engine.execute("INSERT INTO named VALUES (1, 'S1')");
        assertEquals("[1]", answer("SELECT COUNT(*) FROM dated WHERE v NOT IN"
            + " (SELECT named.name FROM named WHERE named.id = dated.id)"));
    }

    @Test
    public void aColumnThatHoldsNoneOfTheKeysStillRefusesTheComparison() {
        engine.execute("CREATE TABLE d (id INT, day DATE)");
        engine.execute("INSERT INTO d VALUES (1, '2026-01-05')");
        final RuntimeException refused = assertThrows(RuntimeException.class,
            new Executable() {
                @Override
                public void execute() {
                    engine.executeQuery("SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM d WHERE d.day = o.v)");
                }
            });
        assertTrue(refused.getMessage().contains("Failed to cast variant value \"k0\" to DATE"), refused.getMessage());
    }
}
