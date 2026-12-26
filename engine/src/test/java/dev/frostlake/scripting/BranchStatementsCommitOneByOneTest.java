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
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Under AUTOCOMMIT each statement of a block commits as it ends, in a branch, a loop and a called procedure as in
 * the block's own statements: the rows written before the statement that fails stay, and the failed one's do not.
 */
public class BranchStatementsCommitOneByOneTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE kept (a INT)");
        engine.execute("CREATE TABLE strict (a INT NOT NULL)");
    }

    private void assertFails(final String block) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(block);
            }
        }, block);
        final String message = String.valueOf(refused.getMessage());
        assertEquals("NULL result in a non-nullable column", message.substring(message.indexOf("NULL result")),
            message);
    }

    private String kept() {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery("SELECT a FROM kept ORDER BY a").getRows()) {
            text.append(text.length() > 0 ? "," : "").append(row.getValue(0));
        }
        return text.toString();
    }

    @Test
    public void aBranchKeepsTheRowsWrittenBeforeItsFailure() {
        assertFails("""
            BEGIN
                IF (TRUE) THEN
                    INSERT INTO kept VALUES (1);
                    INSERT INTO strict VALUES (NULL);
                    INSERT INTO kept VALUES (100);
                END IF;
            END;
            """);
        assertEquals("1", kept());
        assertFails("""
            BEGIN
                CASE
                    WHEN TRUE THEN
                        INSERT INTO kept VALUES (2);
                        INSERT INTO strict SELECT a FROM (SELECT 7 AS a UNION ALL SELECT NULL) ORDER BY a NULLS LAST;
                END CASE;
            END;
            """);
        assertEquals("1,2", kept());
        assertEquals(0, engine.executeQuery("SELECT a FROM strict").getRowCount());
    }

    @Test
    public void aLoopKeepsTheRowsOfTheIterationsBeforeItsFailure() {
        assertFails("""
            BEGIN
                FOR i IN 1 TO 3 DO
                    INSERT INTO kept VALUES (:i);
                    INSERT INTO strict VALUES (IFF(:i = 2, NULL, :i));
                END FOR;
            END;
            """);
        assertEquals("1,2", kept());
        assertFails("""
            DECLARE
                n INT DEFAULT 10;
            BEGIN
                WHILE (n < 13) DO
                    n := n + 1;
                    INSERT INTO kept VALUES (:n);
                    INSERT INTO strict VALUES (IFF(:n = 12, NULL, :n));
                END WHILE;
            END;
            """);
        assertEquals("1,2,11,12", kept());
        assertEquals(2, engine.executeQuery("SELECT a FROM strict").getRowCount());
    }

    @Test
    public void aProceduresBranchKeepsThemToo() {
        engine.execute("""
            CREATE OR REPLACE PROCEDURE writes_then_fails() RETURNS INT LANGUAGE SQL AS $$
            BEGIN
                IF (TRUE) THEN
                    INSERT INTO kept VALUES (5);
                    INSERT INTO strict VALUES (NULL);
                END IF;
                RETURN 1;
            END $$""");
        assertFails("CALL writes_then_fails()");
        assertEquals("5", kept());
    }
}
