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
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for QUALIFY clause with window functions
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class QualifyTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE employees (id INTEGER, name VARCHAR, department VARCHAR, salary INTEGER)");
        engine.execute("INSERT INTO employees VALUES (1, 'Alice', 'Engineering', 100000)");
        engine.execute("INSERT INTO employees VALUES (2, 'Bob', 'Engineering', 95000)");
        engine.execute("INSERT INTO employees VALUES (3, 'Charlie', 'Engineering', 90000)");
        engine.execute("INSERT INTO employees VALUES (4, 'David', 'Sales', 85000)");
        engine.execute("INSERT INTO employees VALUES (5, 'Eve', 'Sales', 80000)");
        engine.execute("INSERT INTO employees VALUES (6, 'Frank', 'Sales', 75000)");
        engine.execute("INSERT INTO employees VALUES (7, 'Grace', 'HR', 70000)");
        engine.execute("INSERT INTO employees VALUES (8, 'Henry', 'HR', 65000)");
    }

    /** The rows of an answer, cells joined by a bar. */
    private static List<String> lines(final ResultSet result) {
        final List<String> lines = new ArrayList<>();
        for (final Row row : result.getRows()) {
            final StringBuilder line = new StringBuilder();
            for (int i = 0; i < row.getValues().size(); i++) {
                line.append(i == 0 ? "" : "|").append(row.getValue(i));
            }
            lines.add(line.toString());
        }
        return lines;
    }

    /** Asserts an answer's rows, whatever order they come in: the queries here give none. */
    private static void assertRows(final ResultSet result, final String... expected) {
        final List<String> lines = lines(result);
        Collections.sort(lines);
        assertEquals(List.of(expected), lines);
    }

    @Test
    @Order(1)
    public void testQualifyWithRowNumber() {
        // Get top 3 employees overall
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY salary DESC) as rank
            FROM employees
            QUALIFY rank <= 3
            """);

        assertRows(result,
            "1|Alice|1", "2|Bob|2", "3|Charlie|3");
    }

    @Test
    @Order(2)
    public void testQualifyWithRowNumberPartition() {
        // Top 2 employees per department: 3 departments (Engineering, Sales, HR) x 2 = 6 rows.
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, department, ROW_NUMBER() OVER (PARTITION BY department ORDER BY salary DESC) as dept_rank
            FROM employees
            QUALIFY dept_rank <= 2
            """);

        assertRows(result,
            "1|Alice|Engineering|1", "2|Bob|Engineering|2", "4|David|Sales|1", "5|Eve|Sales|2", "7|Grace|HR|1",
            "8|Henry|HR|2");
    }

    @Test
    @Order(3)
    public void testQualifyWithRank() {
        // Get employees with rank <= 2
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, RANK() OVER (ORDER BY salary DESC) as rank
            FROM employees
            QUALIFY rank <= 2
            """);

        assertRows(result,
            "1|Alice|1", "2|Bob|2");
    }

    @Test
    @Order(4)
    public void testQualifyWithDenseRank() {
        // Get employees with dense rank = 1
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, DENSE_RANK() OVER (ORDER BY salary DESC) as dense_rank
            FROM employees
            QUALIFY dense_rank = 1
            """);

        assertRows(result,
            "1|Alice|1");
    }

    @Test
    @Order(5)
    public void testQualifyGreaterThan() {
        // Get employees with row number > 5
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY id) as row_num
            FROM employees
            QUALIFY row_num > 5
            """);

        assertRows(result,
            "6|Frank|6", "7|Grace|7", "8|Henry|8");
    }

    @Test
    @Order(6)
    public void testQualifyEquals() {
        // Get employee with row number exactly 3
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY id) as row_num
            FROM employees
            QUALIFY row_num = 3
            """);

        assertRows(result,
            "3|Charlie|3");
    }

    @Test
    @Order(7)
    public void testQualifyWithOrderBy() {
        // QUALIFY filters before ORDER BY
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY salary DESC) as rank
            FROM employees
            QUALIFY rank <= 3
            ORDER BY name
            """);

        assertEquals(List.of("1|Alice|1", "2|Bob|2", "3|Charlie|3"), lines(result));

        // Ordered by name, not by salary: Alice, Bob, Charlie is both, so the order is asked for the other way round.
        final ResultSet descending = engine.executeQuery("""
            SELECT name, ROW_NUMBER() OVER (ORDER BY salary DESC) as rank
            FROM employees
            QUALIFY rank <= 3
            ORDER BY name DESC
            """);
        assertEquals("Charlie", descending.getRows().get(0).getValue(0));
        assertEquals("Bob", descending.getRows().get(1).getValue(0));
        assertEquals("Alice", descending.getRows().get(2).getValue(0));
    }

    @Test
    @Order(8)
    public void testQualifyWithWhere() {
        // Combine WHERE and QUALIFY
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, department, ROW_NUMBER() OVER (ORDER BY salary DESC) as rank
            FROM employees
            WHERE department = 'Engineering'
            QUALIFY rank <= 2
            """);

        assertRows(result,
            "1|Alice|Engineering|1", "2|Bob|Engineering|2");
    }

    @Test
    @Order(9)
    public void testQualifyWithLimit() {
        // Combine QUALIFY and LIMIT
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY salary DESC) as rank
            FROM employees
            QUALIFY rank <= 5
            LIMIT 3
            """);

        assertEquals(3, result.getRowCount(), "Should return 3 rows (LIMIT after QUALIFY)");
        // Which 3 of them is not defined; each is one of the five rows QUALIFY keeps, and none comes twice.
        final List<String> kept = List.of(rowsInAnyOrder(result).split(" ;; "));
        assertTrue(List.of("1|Alice|1", "2|Bob|2", "3|Charlie|3", "4|David|4", "5|Eve|5").containsAll(kept), kept.toString());
        assertEquals(3, new HashSet<>(kept).size(), kept.toString());
    }

    @Test
    @Order(10)
    public void testQualifyNoMatch() {
        // QUALIFY condition that matches nothing
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY id) as row_num
            FROM employees
            QUALIFY row_num > 100
            """);

        assertEquals(0, result.getRowCount(), "Should return 0 rows");
    }

    @Test
    @Order(11)
    public void testQualifyNotEquals() {
        // Use != operator
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY id) as row_num
            FROM employees
            QUALIFY row_num != 1
            """);

        assertRows(result,
            "2|Bob|2", "3|Charlie|3", "4|David|4", "5|Eve|5", "6|Frank|6", "7|Grace|7", "8|Henry|8");
    }

    @Test
    @Order(12)
    public void testQualifyLessThan() {
        // Use < operator
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY id) as row_num
            FROM employees
            QUALIFY row_num < 4
            """);

        assertRows(result,
            "1|Alice|1", "2|Bob|2", "3|Charlie|3");
    }

    @Test
    @Order(13)
    public void testQualifyGreaterThanOrEqual() {
        // Use >= operator
        final ResultSet result = engine.executeQuery("""
            SELECT id, name, ROW_NUMBER() OVER (ORDER BY id DESC) as row_num
            FROM employees
            QUALIFY row_num >= 6
            """);

        assertRows(result,
            "1|Alice|8", "2|Bob|7", "3|Charlie|6");
    }

    @Test
    @Order(14)
    public void testQualifyWithTop() {
        // Combine QUALIFY with TOP
        final ResultSet result = engine.executeQuery("""
            SELECT TOP 2 id, name, ROW_NUMBER() OVER (ORDER BY salary DESC) as rank
            FROM employees
            QUALIFY rank <= 5
            """);

        assertEquals(2, result.getRowCount(), "Should return 2 rows (TOP after QUALIFY)");
        // Which 2 of them is not defined; each is one of the five rows QUALIFY keeps, and none comes twice.
        final List<String> kept = List.of(rowsInAnyOrder(result).split(" ;; "));
        assertTrue(List.of("1|Alice|1", "2|Bob|2", "3|Charlie|3", "4|David|4", "5|Eve|5").containsAll(kept), kept.toString());
        assertEquals(2, new HashSet<>(kept).size(), kept.toString());
    }

    @Test
    @Order(15)
    public void testMultipleWindowFunctionsWithQualify() {
        // Multiple window functions, QUALIFY on one
        final ResultSet result = engine.executeQuery("""
            SELECT id, name,
            ROW_NUMBER() OVER (ORDER BY salary DESC) as overall_rank,
            ROW_NUMBER() OVER (PARTITION BY department ORDER BY salary DESC) as dept_rank
            FROM employees
            QUALIFY overall_rank <= 4
            """);

        assertRows(result,
            "1|Alice|1|1", "2|Bob|2|2", "3|Charlie|3|3", "4|David|4|1");
    }
}
