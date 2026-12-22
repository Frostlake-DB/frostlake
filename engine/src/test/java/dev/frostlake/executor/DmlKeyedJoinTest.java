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
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An UPDATE ... FROM, a DELETE ... USING and a MERGE whose condition equates a target column with a source column
 * pair each row only with the rows its key equals, and answer exactly as pairing every row with every row does:
 * the first joining source wins in source order, NULL keys never meet under {@code =}, values of different
 * notations or numeric kinds that {@code =} finds equal still meet, and a target row two sources would update is refused.
 */
public class DmlKeyedJoinTest extends BaseDatabaseTest {

    private List<String> rows(final String sql) {
        final List<String> values = new ArrayList<>();
        for (final Row row : engine.execute(sql).getResultSets().get(0).getRows()) {
            values.add(String.valueOf(row.getValues()));
        }
        return values;
    }

    private void refused(final String sql, final String expected) {
        assertEquals(expected, assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }).getMessage());
    }

    @Test
    public void updateFromTakesTheFirstJoiningSourceInSourceOrder() {
        engine.execute("CREATE TABLE t (id INT, n INT)");
        engine.execute("INSERT INTO t VALUES (1, 0), (2, 0), (3, 0), (NULL, 0)");
        engine.execute("CREATE TABLE s (id INT, k INT)");
        engine.execute("INSERT INTO s VALUES (2, 20), (1, 10), (2, 21), (NULL, 99), (1, 11)");
        engine.execute("UPDATE t SET n = s.k FROM s WHERE t.id = s.id AND s.k < 21");
        assertEquals(List.of("[1, 10]", "[2, 20]", "[3, 0]", "[null, 0]"),
            rows("SELECT id, n FROM t ORDER BY id NULLS LAST"));
    }

    @Test
    public void updateFromRefusesTwoJoiningSourcesWhenAskedTo() {
        engine.execute("CREATE TABLE t (id INT, n INT)");
        engine.execute("INSERT INTO t VALUES (1, 0), (2, 0)");
        engine.execute("CREATE TABLE s (id INT, k INT)");
        engine.execute("INSERT INTO s VALUES (2, 20), (1, 10), (2, 21)");
        engine.execute("ALTER SESSION SET ERROR_ON_NONDETERMINISTIC_UPDATE = TRUE");
        refused("UPDATE t SET n = s.k FROM s WHERE t.id = s.id",
            "Duplicate row detected during DML action\nRow Values: [2, 0]");
        engine.execute("UPDATE t SET n = s.k FROM s WHERE t.id = s.id AND s.id = 1");
        assertEquals(List.of("[1, 10]", "[2, 0]"), rows("SELECT id, n FROM t ORDER BY id"));
    }

    @Test
    public void keysOfOtherNotationsOrKindsStillMeet() {
        engine.execute("CREATE TABLE t (id NUMBER(10, 2), v VARCHAR, n INT)");
        engine.execute("INSERT INTO t VALUES (1.00, '1', 0), (2.50, 'b', 0), (-0.0, 'x', 0)");
        engine.execute("CREATE TABLE s (id FLOAT, v NUMBER, w VARCHAR)");
        engine.execute("INSERT INTO s VALUES (1, 1, 'B'), (2.5, 2, 'b'), (0.0, 3, 'X')");
        engine.execute("UPDATE t SET n = 1 FROM s WHERE t.id = s.id");
        engine.execute("UPDATE t SET n = n + 100 FROM s WHERE t.v = s.w");
        assertEquals(List.of("[0.00, x, 1]", "[1.00, 1, 1]", "[2.50, b, 101]"),
            rows("SELECT id, v, n FROM t ORDER BY id"));
    }

    @Test
    public void nullSafeEqualityJoinsNullKeys() {
        engine.execute("CREATE TABLE t (id INT, n INT)");
        engine.execute("INSERT INTO t VALUES (1, 0), (NULL, 0)");
        engine.execute("CREATE TABLE s (id INT)");
        engine.execute("INSERT INTO s VALUES (NULL)");
        engine.execute("UPDATE t SET n = 1 FROM s WHERE EQUAL_NULL(t.id, s.id)");
        assertEquals(List.of("[1, 0]", "[null, 1]"), rows("SELECT id, n FROM t ORDER BY id NULLS LAST"));
    }

    @Test
    public void updateFromSeveralSourcesKeysTheSourcesTogether() {
        engine.execute("CREATE TABLE t (id INT, n INT)");
        engine.execute("INSERT INTO t VALUES (1, 0), (2, 0), (3, 0)");
        engine.execute("CREATE TABLE a (id INT, g INT)");
        engine.execute("INSERT INTO a VALUES (1, 7), (2, 8), (3, 9)");
        engine.execute("CREATE TABLE b (g INT, k INT)");
        engine.execute("INSERT INTO b VALUES (8, 80), (7, 70)");
        engine.execute("UPDATE t SET n = b.k FROM a, b WHERE t.id = a.id AND a.g = b.g");
        assertEquals(List.of("[1, 70]", "[2, 80]", "[3, 0]"), rows("SELECT id, n FROM t ORDER BY id"));
    }

    @Test
    public void deleteUsingRemovesOnlyJoinedRows() {
        engine.execute("CREATE TABLE t (id INT, v VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b'), (3, 'c'), (NULL, 'd')");
        engine.execute("CREATE TABLE s (id INT)");
        engine.execute("INSERT INTO s VALUES (3), (1), (1), (NULL)");
        engine.execute("DELETE FROM t USING s WHERE t.id = s.id");
        assertEquals(List.of("[2, b]", "[null, d]"), rows("SELECT id, v FROM t ORDER BY id NULLS LAST"));
    }

    @Test
    public void mergeUpdatesDeletesAndInsertsByKey() {
        engine.execute("CREATE TABLE t (id INT, n INT)");
        engine.execute("INSERT INTO t VALUES (1, 0), (2, 0), (3, 0), (NULL, 0)");
        engine.execute("CREATE TABLE s (id INT, k INT)");
        engine.execute("INSERT INTO s VALUES (2, 20), (3, -1), (4, 40), (NULL, 50)");
        engine.execute("""
            MERGE INTO t USING s ON t.id = s.id
              WHEN MATCHED AND s.k < 0 THEN DELETE
              WHEN MATCHED THEN UPDATE SET n = s.k
              WHEN NOT MATCHED THEN INSERT (id, n) VALUES (s.id, s.k)""");
        assertEquals(List.of("[1, 0]", "[2, 20]", "[4, 40]", "[null, 0]", "[null, 50]"),
            rows("SELECT id, n FROM t ORDER BY id NULLS LAST, n"));
    }

    @Test
    public void mergeRefusesATargetRowTwoSourcesWouldUpdate() {
        engine.execute("CREATE TABLE t (id INT, n INT)");
        engine.execute("INSERT INTO t VALUES (1, 0), (2, 0)");
        engine.execute("CREATE TABLE s (id INT, k INT)");
        engine.execute("INSERT INTO s VALUES (1, 10), (2, 20), (1, 11)");
        refused("MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN UPDATE SET n = s.k",
            "Duplicate row detected during DML action\nRow Values: [1, 0]");
        engine.execute("MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN DELETE");
        assertEquals(List.of(), rows("SELECT id, n FROM t"));
    }

    @Test
    public void mergeKeyedOnAliasesAndSeveralColumns() {
        engine.execute("CREATE TABLE t (a INT, b VARCHAR, n INT)");
        engine.execute("INSERT INTO t VALUES (1, 'x', 0), (1, 'y', 0), (2, 'x', 0)");
        engine.execute("CREATE TABLE s (a INT, b VARCHAR, k INT)");
        engine.execute("INSERT INTO s VALUES (1, 'y', 5), (2, 'x', 6), (2, 'z', 7)");
        engine.execute("""
            MERGE INTO t tt USING (SELECT a, b, k FROM s) ss ON ss.a = tt.a AND tt.b = ss.b
              WHEN MATCHED THEN UPDATE SET n = ss.k
              WHEN NOT MATCHED THEN INSERT (a, b, n) VALUES (ss.a, ss.b, ss.k)""");
        assertEquals(List.of("[1, x, 0]", "[1, y, 5]", "[2, x, 6]", "[2, z, 7]"),
            rows("SELECT a, b, n FROM t ORDER BY a, b"));
    }
}
