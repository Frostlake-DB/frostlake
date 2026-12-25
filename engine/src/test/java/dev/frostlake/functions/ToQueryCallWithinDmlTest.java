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

package dev.frostlake.functions;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A statement that writes may read the rows a CALL written as TO_QUERY's text answers. What the procedure changes
 * belongs to the statement: it is kept with the statement's own changes, and undone where the statement fails.
 */
public class ToQueryCallWithinDmlTest extends MeasuredCellsTestSupport {

    private static final String CONTENTS = "SELECT (SELECT LISTAGG(a, ',') WITHIN GROUP (ORDER BY a) FROM d),"
        + " (SELECT COUNT(*) FROM lg)";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE d (a INT)");
        engine.execute("CREATE TABLE lg (a INT)");
        engine.execute("INSERT INTO d VALUES (1)");
        procedure("reads", "");
        procedure("writes", "INSERT INTO lg VALUES (1);");
        procedure("creates", "CREATE OR REPLACE TABLE made (a INT); INSERT INTO lg VALUES (2);");
        procedure("commits", "BEGIN TRANSACTION; INSERT INTO lg VALUES (3); COMMIT;");
    }

    private void procedure(final String name, final String work) {
        engine.execute("CREATE PROCEDURE " + name + "() RETURNS TABLE (a INT) LANGUAGE SQL AS $$ DECLARE r RESULTSET; "
            + "BEGIN " + work + " r := (SELECT 7 AS a); RETURN TABLE(r); END $$");
    }

    @Test
    public void anInsertReadsTheProceduresRows() {
        assertEngineAnswer("1", "INSERT INTO d SELECT a FROM TABLE(TO_QUERY('CALL reads()'))");
        assertEngineAnswer("1,7|0", CONTENTS);
        assertEngineAnswer("1", "INSERT INTO d SELECT a FROM TABLE(TO_QUERY('CALL writes()'))");
        assertEngineAnswer("1,7,7|1", CONTENTS);
        assertEngineAnswer("1", "INSERT OVERWRITE INTO d SELECT a FROM TABLE(TO_QUERY('CALL writes()'))");
        assertEngineAnswer("7|2", CONTENTS);
    }

    @Test
    public void aProcedureThatEndsTheTransactionLeavesTheStatementItsOwn() {
        assertEngineAnswer("1", "INSERT INTO d SELECT a FROM TABLE(TO_QUERY('CALL creates()'))");
        assertEngineAnswer("1", "INSERT INTO d SELECT a FROM TABLE(TO_QUERY('CALL commits()'))");
        assertEngineAnswer("1,7,7|2", CONTENTS);
    }

    @Test
    public void theOtherStatementsThatWriteReadThemToo() {
        assertEngineAnswer("1", "MERGE INTO d USING (SELECT a FROM TABLE(TO_QUERY('CALL reads()'))) s ON d.a = s.a - 6"
            + " WHEN MATCHED THEN UPDATE SET a = 2");
        assertEngineAnswer("1|0", "UPDATE d SET a = s.a FROM (SELECT a FROM TABLE(TO_QUERY('CALL reads()'))) s"
            + " WHERE d.a = 2");
        assertEngineAnswer("7|0", CONTENTS);
        assertEngineAnswer("1", "DELETE FROM d USING (SELECT a FROM TABLE(TO_QUERY('CALL reads()'))) s"
            + " WHERE d.a = s.a");
        assertEngineAnswer("|0", CONTENTS);
    }

    @Test
    public void whatTheProcedureWroteIsUndoneWithTheStatement() {
        engine.execute("CREATE TABLE n (a INT NOT NULL)");
        assertRefusedHolding("NULL result in a non-nullable column",
            "INSERT INTO n SELECT NULLIF(a, 7) FROM TABLE(TO_QUERY('CALL writes()'))");
        assertEngineAnswer("1|0", CONTENTS);
        engine.execute("BEGIN");
        engine.execute("INSERT INTO d SELECT a FROM TABLE(TO_QUERY('CALL writes()'))");
        assertEngineAnswer("1,7|1", CONTENTS);
        engine.execute("ROLLBACK");
        assertEngineAnswer("1|0", CONTENTS);
    }
}
