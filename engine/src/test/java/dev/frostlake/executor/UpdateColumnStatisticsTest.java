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
import dev.frostlake.storage.Row;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An UPDATE computes every row's new value over the table as the statement found it: a column whose rows all hold
 * one value, which arithmetic over it is folded by, is read so for every row of the statement, and the next
 * statement reads the column as the update left it.
 */
public class UpdateColumnStatisticsTest extends BaseDatabaseTest {

    private List<String> column(final String sql) {
        final List<String> values = new ArrayList<>();
        for (final Row row : engine.execute(sql).getResultSets().get(0).getRows()) {
            values.add(String.valueOf(row.getValues().get(0)));
        }
        return values;
    }

    @Test
    public void everyRowOfAColumnHoldingOneValueIsUpdatedAlike() {
        engine.execute("CREATE TABLE u (id INT, n INT)");
        engine.execute("INSERT INTO u SELECT SEQ4(), 5 FROM TABLE(GENERATOR(ROWCOUNT => 50))");
        engine.execute("UPDATE u SET n = n + 1");
        assertEquals(List.of("6"), column("SELECT DISTINCT n FROM u"));
        engine.execute("UPDATE u SET n = n + 1 WHERE id < 2");
        assertEquals(List.of("7", "7", "6"), column("SELECT n FROM u WHERE id < 3 ORDER BY id"));
        // The column no longer holds one value, and each row is computed from its own.
        engine.execute("UPDATE u SET n = n * 2 + 1");
        assertEquals(List.of("15", "15", "13"), column("SELECT n FROM u WHERE id < 3 ORDER BY id"));
        assertEquals(List.of("48"), column("SELECT COUNT(*) FROM u WHERE n = 13"));
    }

    @Test
    public void aValueReadingTheTableSeesItAsTheStatementBegan() {
        engine.execute("CREATE TABLE u (id INT, n INT)");
        engine.execute("INSERT INTO u VALUES (1, 10), (2, 20), (3, 30)");
        engine.execute("UPDATE u SET n = n + (SELECT MAX(n) FROM u)");
        assertEquals(List.of("40", "50", "60"), column("SELECT n FROM u ORDER BY id"));
        engine.execute("UPDATE u SET n = n + 1, id = id + n");
        assertEquals(List.of("41", "51", "61"), column("SELECT n FROM u ORDER BY n"));
        assertEquals(List.of("41", "52", "63"), column("SELECT id FROM u ORDER BY n"));
    }

    @Test
    public void anUpdateInATransactionReadsItsOwnEarlierWrites() {
        engine.execute("CREATE TABLE u (id INT, n INT)");
        engine.execute("INSERT INTO u VALUES (1, 0), (2, 0), (3, 0)");
        engine.execute("BEGIN");
        engine.execute("UPDATE u SET n = n + 1");
        engine.execute("UPDATE u SET n = n + 1 WHERE id > 1");
        engine.execute("INSERT INTO u VALUES (4, 0)");
        engine.execute("UPDATE u SET n = n + 1");
        engine.execute("COMMIT");
        assertEquals(List.of("2", "3", "3", "1"), column("SELECT n FROM u ORDER BY id"));
    }
}
