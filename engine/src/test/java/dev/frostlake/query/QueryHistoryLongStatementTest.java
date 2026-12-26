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

import org.junit.jupiter.api.Test;

/**
 * A statement longer than the hundred thousand characters the query history keeps of a text: it is listed cut
 * there (documented for QUERY_TEXT; where exactly the cut falls and that nothing marks it are the engine's reading),
 * and everything that reads the statement back by its query ID - its result, the chain it is a stage of, its own
 * LAST_QUERY_ID - reads it as it reads a short one.
 */
public class QueryHistoryLongStatementTest extends MeasuredCellsTestSupport {

    /** The text of the session's statements that begin as given, read by a statement that begins otherwise. */
    private static final String LISTED = " FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION(RESULT_LIMIT => 1000))"
        + " WHERE STARTSWITH(QUERY_TEXT, ";

    private static String repeated(final String piece, final int characters) {
        final StringBuilder text = new StringBuilder(characters);
        while (text.length() < characters) {
            text.append(piece);
        }
        return text.substring(0, characters);
    }

    @Test
    public void aLongStatementIsListedByItsFirstHundredThousandCharacters() {
        // 'qhl1' and the digits: a text of 250,000 characters and more.
        final String statement = "SELECT 'qhl1" + repeated("0123456789", 250_000) + "' AS a";
        engine.execute(statement);
        assertEngineAnswer("100000|" + statement.substring(100_000 - 9, 100_000) + "|SELECT 'qhl101234567",
            "SELECT LENGTH(QUERY_TEXT), RIGHT(QUERY_TEXT, 9), LEFT(QUERY_TEXT, 20)" + LISTED + "'SELECT ''qhl1')");
    }

    @Test
    public void aStatementOfAHundredThousandCharactersIsListedWhole() {
        final String statement = "SELECT 'qhl2" + repeated("x", 100_000 - 18) + "' AS a";
        engine.execute(statement);
        assertEngineAnswer("100000|x' AS a", "SELECT LENGTH(QUERY_TEXT), RIGHT(QUERY_TEXT, 7)" + LISTED
            + "'SELECT ''qhl2')");
        engine.execute("SELECT 'qhl3" + repeated("x", 100_000 - 17) + "' AS a");
        assertEngineAnswer("100000|[xx' AS ]", "SELECT LENGTH(QUERY_TEXT), '[' || RIGHT(QUERY_TEXT, 7) || ']'"
            + LISTED + "'SELECT ''qhl3')");
    }

    @Test
    public void aLongStatementsResultIsReadByItsQueryId() {
        engine.execute("SELECT 'qhl4' AS marker, LENGTH('" + repeated("r", 150_000) + "') AS n");
        assertAnswer("qhl4|150000", "SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
        // The ID the session's last statement answered with is the one the history lists the cut text under.
        engine.execute("SELECT 'qhl5' AS marker, LENGTH('" + repeated("r", 150_000) + "') AS n");
        assertEngineAnswer("true|100000", "SELECT QUERY_ID = LAST_QUERY_ID(), LENGTH(QUERY_TEXT)" + LISTED
            + "'SELECT ''qhl5')");
    }

    @Test
    public void aLongStageOfAChainIsReadByTheNext() {
        assertAnswer("150000", "SELECT '" + repeated("s", 150_000) + "' AS a ->> SELECT LENGTH(a) FROM $1");
    }

    @Test
    public void aLongInsertOfWrittenOutRowsLoadsThemAllAndIsListedByItsBeginning() {
        engine.execute("CREATE OR REPLACE TABLE qhl8 (id NUMBER, name VARCHAR)");
        final StringBuilder insert = new StringBuilder("INSERT INTO qhl8 (id, name) VALUES ");
        for (int i = 0; i < 6_000; i++) {
            insert.append(i == 0 ? "" : ", ").append("(").append(i).append(", 'a name of some length ").append(i)
                .append("')");
        }
        engine.execute(insert.toString());
        assertAnswer("6000|5999|a name of some length 5999", "SELECT COUNT(*), MAX(id), MAX_BY(name, id) FROM qhl8");
        assertEngineAnswer("100000|6000", "SELECT LENGTH(QUERY_TEXT), ROWS_INSERTED" + LISTED
            + "'INSERT INTO qhl8')");
        // Its result is read back by its ID like a short statement's.
        engine.execute(insert.toString().replace("qhl8 (id", "qhl8  (id"));
        assertAnswer("6000", "SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
    }

    @Test
    public void aLongStatementThatFailsIsListedCutWithItsError() {
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'QHL6_MISSING'",
            "SELECT qhl6_missing, '" + repeated("f", 150_000) + "'");
        assertEngineAnswer("100000|true", "SELECT LENGTH(QUERY_TEXT), ERROR_MESSAGE IS NOT NULL" + LISTED
            + "'SELECT qhl6_missing')");
    }

    @Test
    public void aLongStatementThatSetsASecretIsMaskedThenCut() {
        final String head = "CREATE OR REPLACE SECRET qhl7 TYPE = GENERIC_STRING /*";
        final String beforeSecret = "*/ SECRET_STRING = '";
        final int padding = 100_000 - head.length() - beforeSecret.length() - 2;
        engine.execute(head + repeated("p", padding) + beforeSecret + "plainsecretvalue' COMMENT = 'c'");
        assertEngineAnswer("100000|*/ SECRET_STRING = '☺☺|0", "SELECT LENGTH(QUERY_TEXT), RIGHT(QUERY_TEXT, 22),"
            + " POSITION('plain' IN QUERY_TEXT)" + LISTED + "'CREATE OR REPLACE SECRET qhl7')");
    }
}
