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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether a text parses as a script depends on the text alone, so a text a question about its shape found no script
 * in is not parsed again for the next question: a CREATE FUNCTION asks several of one body. The answers stay those of
 * a first parse, however often a text is asked about.
 */
public class UnparseableScriptMemoTest extends BaseDatabaseTest {

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    @Test
    public void functionsWithOneBodyAreCreatedAndAnswerAlike() {
        engine.execute("CREATE FUNCTION memo_a(x INT) RETURNS INT AS 'x + 1'");
        engine.execute("CREATE FUNCTION memo_b(x INT) RETURNS INT AS 'x + 1'");
        engine.execute("CREATE FUNCTION memo_q(x INT) RETURNS INT AS 'SELECT x + 1'");
        final Object answers = engine.executeQuery("SELECT memo_a(1) || '|' || memo_b(2) || '|' || memo_q(3)")
            .getRows().get(0).getValue(0);
        assertEquals("2|3|4", String.valueOf(answers));
    }

    @Test
    public void aRefusedBodyIsRefusedAlikeEveryTime() {
        final String first = refusal("CREATE FUNCTION memo_bad(x INT) RETURNS INT AS 'x +'");
        assertEquals(first, refusal("CREATE FUNCTION memo_bad(x INT) RETURNS INT AS 'x +'"));
    }

    @Test
    public void theShapeQuestionsAnswerAlikeWhenAskedAgain() {
        if (sessionLivesElsewhere()) {
            return;
        }
        final QueryExecutor executor = engine.getExecutor();
        for (int asked = 0; asked < 2; asked++) {
            assertNull(executor.scriptOf("x + 1"));
            assertEquals(0, executor.statementCountOf("x + 1"));
            assertNull(executor.proceduralBlockOf("x + 1"));
            assertNull(executor.queryStatementOf("x + 1"));
            assertNull(executor.subqueryStatement("x + 1"));
            assertFalse(executor.parsesAsScript("x + 1"));
            assertNotNull(executor.queryStatementOf("SELECT x + 1"));
            assertNotNull(executor.subqueryStatement("SELECT x + 1"));
            assertEquals(2, executor.statementCountOf("SELECT 1; SELECT 2"));
            assertNotNull(executor.proceduralBlockOf("BEGIN RETURN 1; END"));
            assertTrue(executor.parsesAsScript("SELECT x + 1"));
        }
    }
}
