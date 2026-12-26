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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * An ASOF join's ON is a conjunction of equalities, each comparing a value of the left side with a value of the right
 * side. Any other conjunct is refused, and the refusal names the first such conjunct as the plan spells it.
 */
public class AsofJoinOnConditionShapeTest extends BaseDatabaseTest {

    private static final String REFUSAL = "SQL compilation error:\nON clause for ASOF JOIN must contain conjunctions "
        + "of equality conditions only. Disjunctions are not allowed. Each side of an equality condition must only "
        + "refer to either the left table or the right table. ";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE q (k INT, t INT)");
        engine.execute("INSERT INTO q VALUES (1, 10), (2, 20)");
        engine.execute("CREATE TABLE r (k INT, t INT, n VARCHAR)");
        engine.execute("INSERT INTO r VALUES (1, 5, 'ok'), (2, 15, 'bad')");
    }

    private static String joined(final String on) {
        return "SELECT q.k, r.t FROM q ASOF JOIN r MATCH_CONDITION (q.t >= r.t) ON " + on + " ORDER BY 1";
    }

    private String refusal(final String sql) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        });
        return refused.getMessage();
    }

    private List<List<Object>> rows(final String sql) {
        final List<List<Object>> rows = new ArrayList<>();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            final List<Object> cells = new ArrayList<>();
            for (final Object value : row.getValues()) {
                cells.add(value instanceof Number ? (Object) Long.valueOf(((Number) value).longValue()) : value);
            }
            rows.add(cells);
        }
        return rows;
    }

    @Test
    public void aComparisonOtherThanEqualityIsRefused() {
        assertEquals(REFUSAL + "Q.T >= R.K is invalid.", refusal(joined("q.t >= r.k")));
    }

    @Test
    public void aDisjunctionIsRefusedWhole() {
        assertEquals(REFUSAL + "(Q.K = R.K) OR (Q.K = 1) is invalid.", refusal(joined("q.k = r.k OR q.k = 1")));
    }

    @Test
    public void aConjunctThatIsNoEqualityIsNamedAlone() {
        assertEquals(REFUSAL + "R.N <> 'bad' is invalid.", refusal(joined("q.k = r.k AND r.n <> 'bad'")));
        assertEquals(REFUSAL + "TRUE is invalid.", refusal(joined("(r.k = q.k) AND TRUE")));
    }

    @Test
    public void anEqualityThatDoesNotCompareTheTwoSidesIsRefused() {
        assertEquals(REFUSAL + "Q.K = 1 is invalid.", refusal(joined("q.k = r.k AND q.k = 1")));
        assertEquals(REFUSAL + "Q.T = Q.K is invalid.", refusal(joined("q.k = r.k AND q.t = q.k")));
    }

    @Test
    public void aNegatedInequalityIsRefused() {
        assertEquals(REFUSAL + "NOT(Q.K <> R.K) is invalid.", refusal(joined("NOT (q.k <> r.k)")));
    }

    @Test
    public void anEqualitySideReadingBothTablesIsRefused() {
        assertEquals(REFUSAL + "(Q.K + R.K) = (2 * R.K) is invalid.", refusal(joined("q.k + r.k = 2 * r.k")));
    }

    @Test
    public void theRefusalIsRaisedOverEmptyTablesToo() {
        engine.execute("CREATE TABLE eq (k INT, t INT)");
        engine.execute("CREATE TABLE er (k INT, t INT)");
        assertEquals(REFUSAL + "EQ.T >= ER.K is invalid.", refusal(
            "SELECT eq.k FROM eq ASOF JOIN er MATCH_CONDITION (eq.t >= er.t) ON eq.t >= er.k"));
    }

    @Test
    public void equalitiesOfExpressionsOverOneSideEachAreAnswered() {
        final List<List<Object>> matched = Arrays.asList(
            Arrays.<Object>asList(1L, 5L), Arrays.<Object>asList(2L, 15L));
        assertEquals(matched, rows(joined("q.k + 1 = r.k + 1")));
        assertEquals(matched, rows(joined("q.k = r.k")));
        assertEquals(matched, rows(joined("r.k = q.k")));
        assertEquals(matched, rows(joined("r.k = q.k AND q.k + 1 = r.k + 1")));
    }
}
