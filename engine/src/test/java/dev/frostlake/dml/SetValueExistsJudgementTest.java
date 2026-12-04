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

package dev.frostlake.dml;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An EXISTS in an UPDATE's or a MERGE's SET value is judged as a select item of a query over the target is: one
 * whose subquery reads the target only through a test of a column holding NULLs beside other values is refused at
 * the EXISTS, where an equality or a range correlation is answered, and the same filter in the WHERE is answered
 * (live-verified).
 */
public class SetValueExistsJudgementTest extends MeasuredCellsTestSupport {

    private static final String MERGE = "MERGE INTO tm USING (SELECT 1 q) src ON tm.a = src.q WHEN MATCHED THEN "
        + "UPDATE SET b = ";

    @BeforeEach
    public void createTables() {
        engine.execute("CREATE TABLE i (k INT, v INT)");
        engine.execute("INSERT INTO i VALUES (1, 10), (NULL, 20)");
        engine.execute("CREATE TABLE tm (k INT, a INT, b BOOLEAN, s VARCHAR)");
        engine.execute("INSERT INTO tm VALUES (1, 2, TRUE, 'x'), (NULL, 3, FALSE, 'y'), (2, 5, NULL, 'z')");
    }

    @Test
    public void aNullTestOfTheTargetIsRefusedAtTheExists() {
        assertRefusedAt(18, "UPDATE tm SET b = EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL)");
        assertRefusedAt(22, "UPDATE tm SET b = NOT EXISTS (SELECT 1 FROM i WHERE tm.k IS NOT NULL)");
        assertRefusedAt(18, "UPDATE tm SET b = EXISTS (SELECT 1 FROM i WHERE i.k = tm.k AND tm.k IS NULL)");
        assertRefusedAt(23, "UPDATE tm SET b = (NOT EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL))");
        assertRefusedAt(86, MERGE + "EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL)");
        assertRefusedAt(90, MERGE + "NOT EXISTS (SELECT 1 FROM i WHERE tm.k IS NOT NULL)");
        assertRefusedAt(86, MERGE + "EXISTS (SELECT 1 FROM i WHERE i.k = tm.k AND tm.k IS NULL)");
        assertRefusedAt(91, MERGE + "(NOT EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL))");
    }

    @Test
    public void otherCorrelationsAreAnswered() {
        final String[] values = {
            "EXISTS (SELECT 1 FROM i WHERE i.k = tm.k)",
            "EXISTS (SELECT 1 FROM i WHERE i.k > tm.k)",
            "EXISTS (SELECT 1 FROM i WHERE i.v > tm.a)",
            "EXISTS (SELECT 1 FROM i WHERE i.k = tm.k OR i.v = tm.a)",
            "EXISTS (SELECT tm.k FROM i)",
            "EXISTS (SELECT 1 FROM i WHERE tm.a IS NULL)",
            "EXISTS (SELECT 1 FROM i WHERE COALESCE(tm.k, 0) = i.k)",
            "a IN (SELECT v FROM i WHERE tm.k IS NULL)",
        };
        for (final String value : values) {
            engine.execute("UPDATE tm SET b = " + value);
            engine.execute(MERGE + value);
        }
        engine.execute("UPDATE tm SET a = 1 WHERE EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL)");
        assertAnswer("1|2 ;; 2|5 ;; null|1", "SELECT k, a FROM tm ORDER BY k");
    }

    private void assertRefusedAt(final int position, final String sql) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        });
        assertEquals("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position "
            + position, refused.getMessage(), sql);
    }
}
