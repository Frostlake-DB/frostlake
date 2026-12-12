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
package dev.frostlake;

import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What planning reads of a statement as it is written is read once and kept with the statement: a statement run
 * again, and one refused, answer as they did the first time.
 */
public class RepeatedPlanningTest extends BaseDatabaseTest {

    @Test
    public void aStarNamesItsColumnsTheSameEachTimeItIsRead() {
        engine.execute("CREATE TABLE odd (\"a b\" INT, \"DEFAULT\" INT, \"lower\" INT, plain INT, \"TRUE\" INT)");
        engine.execute("INSERT INTO odd VALUES (1, 2, 3, 4, 5)");
        for (int i = 0; i < 3; i++) {
            final ResultSet rows = engine.executeQuery("SELECT * FROM odd");
            assertEquals(5, rows.getColumns().size());
            assertEquals("a b", rows.getColumns().get(0).getName());
            assertEquals("DEFAULT", rows.getColumns().get(1).getName());
            assertEquals("lower", rows.getColumns().get(2).getName());
            assertEquals("PLAIN", rows.getColumns().get(3).getName());
            assertEquals("TRUE", rows.getColumns().get(4).getName());
            assertEquals("[1, 2, 3, 4, 5]", String.valueOf(rows.getRows().get(0).getValues()));
        }
    }

    @Test
    public void aFrameWithoutAnOrderIsRefusedEachTimeAndAGoodOneAnswersEachTime() {
        engine.execute("CREATE TABLE w (k INT, g INT)");
        engine.execute("INSERT INTO w VALUES (1, 1), (2, 1), (3, 2)");
        final String refused = "SELECT k, (SELECT SUM(k) OVER (ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM w LIMIT 1) "
            + "FROM w";
        final String answered = "SELECT k, SUM(k) OVER (PARTITION BY g ORDER BY k ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) "
            + "AS s FROM (SELECT k, g FROM w) ORDER BY k";
        for (int i = 0; i < 3; i++) {
            final RuntimeException first = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.executeQuery(refused);
                }
            });
            assertTrue(first.getMessage().contains("Window frame requires an ORDER BY clause"), first.getMessage());
            final ResultSet rows = engine.executeQuery(answered);
            assertEquals("[1, 1]", String.valueOf(rows.getRows().get(0).getValues()));
            assertEquals("[2, 3]", String.valueOf(rows.getRows().get(1).getValues()));
            assertEquals("[3, 3]", String.valueOf(rows.getRows().get(2).getValues()));
        }
    }

    @Test
    public void aColumnNoStatementReadsStaysUnreadEachTimeTheStatementRuns() {
        engine.execute("CREATE TABLE s (n INT, t VARCHAR)");
        engine.execute("INSERT INTO s VALUES (1, 'abcdefgh')");
        engine.execute("CREATE VIEW narrow AS SELECT n, CAST(t AS VARCHAR(5)) AS short FROM s");
        engine.execute("CREATE TABLE kept (n INT)");
        final String block = "BEGIN INSERT INTO kept SELECT n FROM narrow; "
            + "INSERT INTO kept WITH c AS (SELECT n, CAST(t AS VARCHAR(5)) AS short FROM s) SELECT n FROM c; "
            + "INSERT INTO kept SELECT n FROM (SELECT n, CAST(t AS VARCHAR(5)) AS short FROM s) ORDER BY n; END";
        for (int i = 1; i <= 3; i++) {
            engine.execute(block);
            assertEquals(String.valueOf(3 * i),
                String.valueOf(engine.executeQuery("SELECT COUNT(*) FROM kept").getRows().get(0).getValues().get(0)));
            // The column is refused where a statement does read it, the same statement's tree or not.
            final RuntimeException read = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.executeQuery("SELECT short FROM narrow");
                }
            });
            assertTrue(read.getMessage().contains("too long"), read.getMessage());
        }
    }
}
