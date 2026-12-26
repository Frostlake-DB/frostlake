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

import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A QUALIFY over a ROW_NUMBER whose keys are columns numbers the rows as a select list's ROW_NUMBER does: ties keep
 * the order the rows came in, NULLs stand where the key puts them, a collation decides which texts are one key.
 */
public class QualifyRowNumberOverColumnsTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE q (id INT, k INT, name VARCHAR, ci VARCHAR COLLATE 'en-ci', f FLOAT, d DATE,"
            + " v VARIANT, \"low\" INT)");
        final Random random = new Random(11);
        final StringBuilder rows = new StringBuilder();
        for (int id = 0; id < 240; id++) {
            rows.append(id == 0 ? "" : ", ").append("(").append(id).append(", ")
                .append(random.nextInt(8) == 0 ? "NULL" : String.valueOf(random.nextInt(30))).append(", ")
                .append(random.nextInt(8) == 0 ? "NULL" : "'n" + random.nextInt(9) + "'").append(", ")
                .append(random.nextBoolean() ? "'ab" : "'AB").append(random.nextInt(4)).append("', ")
                .append(random.nextInt(3)).append(".5, '2024-01-0").append(1 + random.nextInt(9)).append("', ")
                .append(random.nextInt(7)).append(", ").append(random.nextInt(5)).append(")");
        }
        engine.execute("INSERT INTO q SELECT column1, column2, column3, column4, column5, column6,"
            + " column7::VARIANT, column8 FROM VALUES " + rows);
    }

    private void assertNumberedAlike(final String window) {
        for (int number = 1; number <= 3; number++) {
            assertEquals(
                engine.executeQuery("SELECT id FROM (SELECT id, ROW_NUMBER() OVER (" + window + ") AS n FROM q)"
                    + " WHERE n = " + number + " ORDER BY id").getRows().toString(),
                engine.executeQuery("SELECT id FROM q QUALIFY ROW_NUMBER() OVER (" + window + ") = " + number
                    + " ORDER BY id").getRows().toString(), window + " = " + number);
        }
    }

    @Test
    public void columnsNumberTheRowsAsASelectListDoes() {
        for (final String partition : new String[] {"", "PARTITION BY k", "PARTITION BY name, k", "PARTITION BY ci",
                "PARTITION BY f", "PARTITION BY v", "PARTITION BY \"low\", D"}) {
            for (final String order : new String[] {"ORDER BY id", "ORDER BY id DESC", "ORDER BY name, id",
                    "ORDER BY k DESC, id", "ORDER BY k NULLS FIRST, id DESC", "ORDER BY k DESC NULLS LAST, id",
                    "ORDER BY ci, id", "ORDER BY d DESC, f, id", "ORDER BY v, id", "ORDER BY \"low\" DESC, id"}) {
                assertNumberedAlike(partition + " " + order);
            }
        }
    }

    @Test
    public void rowsThatTieKeepTheOrderTheyCameIn() {
        assertEquals("[[1, a], [4, b]]", engine.executeQuery("SELECT * FROM (SELECT column1 AS id, column2 AS k FROM"
            + " VALUES (1, 'a'), (2, 'a'), (4, 'b'), (3, 'b')) QUALIFY ROW_NUMBER() OVER (PARTITION BY k ORDER BY k)"
            + " = 1 ORDER BY id").getRows().toString());
    }

    @Test
    public void aRowTheInputHoldsTwiceIsNumberedTwice() {
        assertEquals("[[7]]", engine.executeQuery("WITH c AS (SELECT 7 AS id), b AS (SELECT * FROM c UNION ALL"
            + " SELECT * FROM c) SELECT id FROM b QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY id) = 2")
            .getRows().toString());
    }

    @Test
    public void aSelectAliasAndAJoinsColumnAreReadAsBefore() {
        assertEquals("[[3, 1]]", engine.executeQuery("SELECT column1 AS id, column2 % 2 AS odd FROM VALUES (1, 1),"
            + " (3, 3), (2, 5) QUALIFY ROW_NUMBER() OVER (PARTITION BY odd ORDER BY id DESC) = 1").getRows()
            .toString());
        assertEquals("[[2, 20]]", engine.executeQuery("SELECT a.id, b.w FROM (SELECT column1 AS id FROM VALUES (1),"
            + " (2)) a JOIN (SELECT column1 AS id, column2 AS w FROM VALUES (1, 10), (2, 20)) b ON a.id = b.id"
            + " QUALIFY ROW_NUMBER() OVER (ORDER BY w DESC) = 1").getRows().toString());
    }

    @Test
    public void aKeyWhoseValueFaultsRaisesOverOneRowToo() {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT id FROM (SELECT column1 AS id, 1 / column2 AS x FROM VALUES (1, 0))"
                    + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY x) = 1");
            }
        });
        assertTrue(refused.getMessage().contains("Division by zero"), refused.getMessage());
    }
}
