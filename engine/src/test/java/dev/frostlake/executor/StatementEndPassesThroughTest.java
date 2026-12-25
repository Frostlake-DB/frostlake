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
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.types.NumericType;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A cancel or a timeout that reaches a statement deep in what it computes ends the statement in its own words: a SQL
 * function's body does not wrap it, a relation read for its columns alone does not swallow it, and the query history
 * records it under its own code. A function of the test's own ends the statement where it is computed.
 */
public class StatementEndPassesThroughTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "ends the statement by a function of its own");
        register("ENDS_CANCELED", StatementCanceledException.canceled());
        register("ENDS_TIMED_OUT", StatementCanceledException.timedOut(7));
    }

    private void register(final String name, final RuntimeException end) {
        engine.getFunctionRegistry().register(new BuiltInFunction(name, NumericType.NUMBER) {
            @Override
            public Object evaluate(final List<Object> args) {
                throw end;
            }

            @Override
            public int getMinArgCount() {
                return 0;
            }

            @Override
            public int getMaxArgCount() {
                return 1;
            }
        });
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    private static final String TIMED_OUT = "Statement reached its statement or warehouse timeout of 7 second(s) and"
        + " was canceled.";

    @Test
    public void aSqlFunctionsBodyDoesNotWrapIt() {
        engine.execute("CREATE FUNCTION expression_body() RETURNS INT AS 'ENDS_CANCELED() + 1'");
        engine.execute("CREATE FUNCTION body_with_argument(x INT) RETURNS INT AS 'x + ENDS_TIMED_OUT()'");
        engine.execute("CREATE FUNCTION query_body() RETURNS INT AS 'SELECT MAX(ENDS_CANCELED(n)) FROM (SELECT 1 AS n)'");
        engine.execute("CREATE FUNCTION nested() RETURNS INT AS 'expression_body() + 1'");
        assertEquals("SQL execution canceled", refusal("SELECT expression_body()"));
        assertEquals(TIMED_OUT, refusal("SELECT body_with_argument(1)"));
        assertEquals("SQL execution canceled", refusal("SELECT query_body()"));
        assertEquals("SQL execution canceled", refusal("SELECT nested()"));
    }

    @Test
    public void aViewReadForItsColumnsAloneIsNotCreated() {
        assertEquals("SQL execution canceled", refusal("CREATE VIEW v AS SELECT ENDS_CANCELED() AS n"));
        assertEquals(TIMED_OUT, refusal("CREATE VIEW v AS SELECT ENDS_TIMED_OUT() AS n"));
        assertFalse(engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").hasViewExact("V"));
    }

    @Test
    public void theHistoryRecordsItsOwnCode() {
        refusal("SELECT ENDS_CANCELED() AS history_probe");
        refusal("SELECT ENDS_TIMED_OUT() AS history_probe");
        final ResultSet listed = engine.executeQuery("""
            SELECT error_code, error_message FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY())
            WHERE query_text LIKE 'SELECT ENDS%' ORDER BY error_code""");
        assertEquals("[604, SQL execution canceled]", String.valueOf(listed.getRows().get(0).getValues())
            .replace("000604", "604"));
        assertEquals("[630, " + TIMED_OUT + "]", String.valueOf(listed.getRows().get(1).getValues())
            .replace("000630", "630"));
    }
}
