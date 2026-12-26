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

package dev.frostlake.scripting;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code CASE … WHEN … END CASE} as a procedural <em>statement</em> (Snowflake Scripting), run in anonymous
 * BEGIN…END blocks. Covers the searched form ({@code CASE WHEN <cond> THEN …}) and the simple form
 * ({@code CASE <operand> WHEN <value> THEN …}), the ELSE fallback, first-match-wins, and the
 * no-match-without-ELSE no-op. (This is distinct from CASE as an <em>expression</em>, which is covered by
 * the procedural-expression tests.)
 */
public class CaseStatementTest extends BaseDatabaseTest {

    private int runReturningInt(final String block) {
        final ResultSet rs = engine.executeQuery(block);
        return ((Number) rs.getRows().get(0).getValue(0)).intValue();
    }

    @Test
    public void searchedCaseTakesFirstTrueBranch() {
        assertEquals(20, runReturningInt("""
            BEGIN
                LET x INTEGER := 2;
                LET result INTEGER := 0;
                CASE
                    WHEN x = 1 THEN result := 10;
                    WHEN x = 2 THEN result := 20;
                    ELSE result := 99;
                END CASE;
                RETURN result;
            END;
            """));
    }

    @Test
    public void searchedCaseFallsToElseWhenNoMatch() {
        assertEquals(99, runReturningInt("""
            BEGIN
                LET x INTEGER := 7;
                LET result INTEGER := 0;
                CASE
                    WHEN x = 1 THEN result := 10;
                    WHEN x = 2 THEN result := 20;
                    ELSE result := 99;
                END CASE;
                RETURN result;
            END;
            """));
    }

    @Test
    public void simpleCaseMatchesOperandValue() {
        assertEquals(20, runReturningInt("""
            BEGIN
                LET x INTEGER := 2;
                LET result INTEGER := 0;
                CASE x
                    WHEN 1 THEN result := 10;
                    WHEN 2 THEN result := 20;
                    ELSE result := 99;
                END CASE;
                RETURN result;
            END;
            """));
    }

    @Test
    public void noMatchWithoutElseIsANoOp() {
        // No branch matches and there is no ELSE → CASE does nothing, result keeps its initial value.
        assertEquals(0, runReturningInt("""
            BEGIN
                LET x INTEGER := 7;
                LET result INTEGER := 0;
                CASE
                    WHEN x = 1 THEN result := 10;
                    WHEN x = 2 THEN result := 20;
                END CASE;
                RETURN result;
            END;
            """));
    }

    @Test
    public void firstMatchingBranchWins() {
        // Both conditions are true; the first matching branch must be taken.
        assertEquals(1, runReturningInt("""
            BEGIN
                LET x INTEGER := 5;
                LET result INTEGER := 0;
                CASE
                    WHEN x > 0 THEN result := 1;
                    WHEN x > 1 THEN result := 2;
                END CASE;
                RETURN result;
            END;
            """));
    }

    /** The branch a simple CASE over {@code operand} takes: "when" or "else", in a block that declares x. */
    private String branch(final String declaration, final String operand, final String when) {
        return String.valueOf(engine.executeQuery("DECLARE " + declaration + "; BEGIN CASE (" + operand + ") WHEN "
            + when + " THEN RETURN 'when'; ELSE RETURN 'else'; END CASE; END").getRows().get(0).getValue(0));
    }

    /** What {@code IF (x = y)} answers for the two, in the words {@link #branch} uses. */
    private String compared(final String declaration, final String operand, final String when) {
        return String.valueOf(engine.executeQuery("DECLARE " + declaration + "; BEGIN IF (" + operand + " = " + when
            + ") THEN RETURN 'when'; ELSE RETURN 'else'; END IF; END").getRows().get(0).getValue(0));
    }

    @Test
    public void simpleCaseComparesAsAnIfDoes() {
        final String[][] cells = {
            {"x INT DEFAULT 1", "x", "1", "when"},
            {"x INT DEFAULT 1", "x", "2", "else"},
            {"x INT DEFAULT 1", "x", "1.0", "when"},
            {"x INT DEFAULT 1", "x", "'1'", "when"},
            {"x NUMBER(10,2) DEFAULT 1.00", "x", "1", "when"},
            {"x NUMBER(10,2) DEFAULT 1.25", "x", "1", "else"},
            {"x FLOAT DEFAULT 1", "x", "1", "when"},
            {"x DECFLOAT DEFAULT 1", "x", "1", "when"},
            {"x VARCHAR DEFAULT '1'", "x", "1", "when"},
            {"x VARCHAR DEFAULT 'a'", "x", "'a'", "when"},
            {"x VARCHAR DEFAULT 'a'", "x", "'A'", "else"},
            {"x DATE DEFAULT '2024-01-02'::DATE", "x", "'2024-01-02'", "when"},
            {"x DATE DEFAULT '2024-01-02'::DATE", "x", "'2024-01-03'::DATE", "else"},
            {"x BOOLEAN DEFAULT TRUE", "x", "TRUE", "when"},
            {"x BOOLEAN DEFAULT FALSE", "x", "FALSE", "when"},
            {"x INT DEFAULT 6", "x / 3", "2", "when"},
        };
        for (final String[] cell : cells) {
            final String shown = String.join(" | ", cell);
            assertEquals(cell[3], compared(cell[0], cell[1], cell[2]), shown);
            assertEquals(cell[3], branch(cell[0], cell[1], cell[2]), shown);
        }
    }

    /** The statement compares its texts without a collation, where the CASE expression compares under it. */
    @Test
    public void aCollationDecidesNoWhen() {
        assertEquals("else", branch("x INT", "COLLATE('a', 'en-ci')", "'A'"));
        assertEquals("when", branch("x INT", "COLLATE('a', 'en-ci')", "'a'"));
        assertEquals("when", String.valueOf(engine.executeQuery("BEGIN RETURN CASE COLLATE('a', 'en-ci') WHEN 'A' THEN "
            + "'when' ELSE 'else' END; END").getRows().get(0).getValue(0)));
        if (!isLiveSnowflake()) {
            assertEquals("else", branch("x VARCHAR DEFAULT 'a'", "x COLLATE 'en-ci'", "'A'"));
            assertEquals("else", branch("x VARCHAR DEFAULT 'a'", "x", "COLLATE('A', 'en-ci')"));
            assertEquals("else", branch("x VARCHAR DEFAULT 'a'", "x COLLATE 'en-ci'", "'A' COLLATE 'fr'"));
        }
    }

    @Test
    public void nullMatchesNoWhen() {
        assertEquals("else", branch("x INT DEFAULT NULL", "x", "1"));
        assertEquals("else", branch("x INT DEFAULT NULL", "x", "NULL"));
        assertEquals("else", branch("x INT DEFAULT NULL", "x", "TRUE"));
        assertEquals("else", branch("x BOOLEAN DEFAULT NULL", "x", "TRUE"));
        assertEquals("else", branch("x INT DEFAULT 1", "x", "NULL"));
        assertEquals("else", branch("x INT DEFAULT 1", "NULL", "1"));
    }

    @Test
    public void theFirstEqualWhenRunsAndTheOperandIsReadOnce() {
        engine.execute("CREATE SEQUENCE sq");
        assertEquals(3, runReturningInt("""
            BEGIN
                LET n INTEGER := 0;
                CASE ((SELECT sq.NEXTVAL))
                    WHEN 3 THEN n := 1;
                    WHEN 2 THEN n := 2;
                    WHEN 1.0 THEN n := 3;
                    WHEN 1 THEN n := 4;
                END CASE;
                RETURN n;
            END;
            """));
        assertEquals(2, runReturningInt("SELECT sq.NEXTVAL"));
    }

    @Test
    public void valuesThatDoNotCompareFailAsTheIfDoes() {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                branch("x VARCHAR DEFAULT 'a'", "x", "1");
            }
        });
        final RuntimeException asIf = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                compared("x VARCHAR DEFAULT 'a'", "x", "1");
            }
        });
        assertEquals("Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 51 : "
            + "Numeric value 'a' is not recognized", refused.getMessage());
        assertEquals("Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 41 : "
            + "Numeric value 'a' is not recognized", asIf.getMessage());
    }
}
