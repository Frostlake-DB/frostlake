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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for basic SELECT queries
 */
public class SelectBasicTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("""
            CREATE TABLE employees (
            id INTEGER,
            name VARCHAR,
            department VARCHAR,
            salary INTEGER,
            age INTEGER
            )
            """);

        // Insert test data
        engine.execute("INSERT INTO employees VALUES (1, 'Alice', 'Engineering', 90000, 30)");
        engine.execute("INSERT INTO employees VALUES (2, 'Bob', 'Sales', 70000, 35)");
        engine.execute("INSERT INTO employees VALUES (3, 'Charlie', 'Engineering', 95000, 28)");
        engine.execute("INSERT INTO employees VALUES (4, 'Diana', 'Sales', 75000, 32)");
        engine.execute("INSERT INTO employees VALUES (5, 'Eve', 'Engineering', 85000, 29)");
        engine.execute("INSERT INTO employees VALUES (6, 'Frank', 'HR', 65000, 40)");
    }

    @Test
    public void testSelectAll() {
        final ResultSet result = engine.executeQuery("SELECT * FROM employees");
        assertEquals(6, result.getRowCount());
        assertEquals(5, result.getColumnCount());
        assertEquals("1|Alice|Engineering|90000|30 ;; 2|Bob|Sales|70000|35 ;; 3|Charlie|Engineering|95000|28 ;;"
            + " 4|Diana|Sales|75000|32 ;; 5|Eve|Engineering|85000|29 ;; 6|Frank|HR|65000|40",
            rowsInAnyOrder(result));
    }

    @Test
    public void testSelectSpecificColumns() {
        final ResultSet result = engine.executeQuery("SELECT name, department FROM employees");
        assertEquals(6, result.getRowCount());
        assertEquals(2, result.getColumnCount());
        assertEquals("Alice|Engineering ;; Bob|Sales ;; Charlie|Engineering ;; Diana|Sales ;; Eve|Engineering ;; Frank|HR",
            rowsInAnyOrder(result));
    }

    @Test
    public void testSelectWithLimit() {
        final ResultSet result = engine.executeQuery("SELECT * FROM employees LIMIT 3");
        assertEquals(3, result.getRowCount());
        // Which three is not defined; each is a whole row of the table, and none comes twice.
        final List<String> all = List.of(rowsInAnyOrder(engine.executeQuery("SELECT * FROM employees")).split(" ;; "));
        final List<String> limited = List.of(rowsInAnyOrder(result).split(" ;; "));
        assertTrue(all.containsAll(limited), limited.toString());
        assertEquals(3, new HashSet<>(limited).size(), limited.toString());
    }

    @Test
    public void testSelectCount() {
        final ResultSet result = engine.executeQuery("SELECT COUNT(*) FROM employees");
        assertEquals(1, result.getRowCount());
        assertEquals(6L, ((Number) result.getRows().get(0).getValue(0)).longValue());
    }

    @Test
    public void testSelectFromEmptyTable() {
        engine.execute("CREATE TABLE empty_table (id INTEGER, name VARCHAR)");
        final ResultSet result = engine.executeQuery("SELECT * FROM empty_table");
        assertEquals(0, result.getRowCount());
        assertEquals(2, result.getColumnCount());
    }

    @Test
    public void testSelectWithTrailingComma() {
        final ResultSet result = engine.executeQuery("SELECT id, name, department, FROM employees");
        assertEquals(6, result.getRowCount());
        assertEquals(3, result.getColumnCount());
        assertEquals("1|Alice|Engineering ;; 2|Bob|Sales ;; 3|Charlie|Engineering ;; 4|Diana|Sales ;;"
            + " 5|Eve|Engineering ;; 6|Frank|HR",
            rowsInAnyOrder(result));
    }

    @Test
    public void testSelectWithTrailingCommaAndWhere() {
        final ResultSet result = engine.executeQuery("SELECT name, department, FROM employees WHERE age > 30");
        assertEquals(3, result.getRowCount());
        assertEquals(2, result.getColumnCount());
        assertEquals("Bob|Sales ;; Diana|Sales ;; Frank|HR", rowsInAnyOrder(result));
    }

    @Test
    public void testSelectWithTrailingCommaMultipleColumns() {
        final ResultSet result = engine.executeQuery("""
            SELECT
                id,
                name,
                department,
                salary,
            FROM employees
            """);
        assertEquals(6, result.getRowCount());
        assertEquals(4, result.getColumnCount());
        assertEquals("1|Alice|Engineering|90000 ;; 2|Bob|Sales|70000 ;; 3|Charlie|Engineering|95000 ;;"
            + " 4|Diana|Sales|75000 ;; 5|Eve|Engineering|85000 ;; 6|Frank|HR|65000",
            rowsInAnyOrder(result));
    }

    @Test
    public void testSelectWithTrailingCommaAndOrderBy() {
        final ResultSet result = engine.executeQuery("""
            SELECT
                name,
                salary,
            FROM employees
            ORDER BY salary DESC
            """);
        assertEquals(6, result.getRowCount());
        assertEquals(2, result.getColumnCount());
        final List<String> names = new ArrayList<>();
        for (final Row row : result.getRows()) {
            names.add(row.getValue(0) + "|" + row.getValue(1));
        }
        assertEquals(List.of("Charlie|95000", "Alice|90000", "Eve|85000", "Diana|75000", "Bob|70000", "Frank|65000"), names);
    }

    @Test
    public void testSelectWithTrailingCommaAndGroupBy() {
        final ResultSet result = engine.executeQuery("""
            SELECT
                department,
                COUNT(*),
            FROM employees
            GROUP BY department
            """);
        assertEquals(3, result.getRowCount());
        assertEquals(2, result.getColumnCount());
        assertEquals("Engineering|3 ;; HR|1 ;; Sales|2", rowsInAnyOrder(result));
    }

    @Test
    public void testSelectWithTrailingCommaAndJoin() {
        engine.execute("CREATE TABLE departments (name VARCHAR, budget INTEGER)");
        engine.execute("INSERT INTO departments VALUES ('Engineering', 1000000)");
        engine.execute("INSERT INTO departments VALUES ('Sales', 500000)");
        engine.execute("INSERT INTO departments VALUES ('HR', 300000)");

        final ResultSet result = engine.executeQuery("""
            SELECT
                e.name,
                e.department,
                d.budget,
            FROM employees e
            JOIN departments d ON e.department = d.name
            """);
        assertEquals(6, result.getRowCount());
        assertEquals(3, result.getColumnCount());
        assertEquals("Alice|Engineering|1000000 ;; Bob|Sales|500000 ;; Charlie|Engineering|1000000 ;;"
            + " Diana|Sales|500000 ;; Eve|Engineering|1000000 ;; Frank|HR|300000",
            rowsInAnyOrder(result));
    }

    @Test
    public void testSelectWithTrailingCommaInSubquery() {
        final ResultSet result = engine.executeQuery("""
            SELECT * FROM (
                SELECT
                    id,
                    name,
                    department,
                FROM employees
            )
            """);
        assertEquals(6, result.getRowCount());
        assertEquals(3, result.getColumnCount());
        assertEquals("1|Alice|Engineering ;; 2|Bob|Sales ;; 3|Charlie|Engineering ;; 4|Diana|Sales ;;"
            + " 5|Eve|Engineering ;; 6|Frank|HR",
            rowsInAnyOrder(result));
    }

    @Test
    public void testSelectSingleColumnWithTrailingComma() {
        final ResultSet result = engine.executeQuery("SELECT name, FROM employees");
        assertEquals(6, result.getRowCount());
        assertEquals(1, result.getColumnCount());
        assertEquals("Alice ;; Bob ;; Charlie ;; Diana ;; Eve ;; Frank", rowsInAnyOrder(result));
    }

    @Test
    public void testSelectStarNotAffectedByTrailingComma() {
        final ResultSet result = engine.executeQuery("SELECT *, FROM employees ORDER BY id");
        assertEquals(6, result.getRowCount());
        assertEquals(5, result.getColumnCount());
        assertEquals("Alice", result.getRows().get(0).getValue(1));
        assertEquals("Frank", result.getRows().get(5).getValue(1));
    }

    @Test
    public void testSelectWithTrailingCommaAndAlias() {
        final ResultSet result = engine.executeQuery("""
            SELECT
                id AS emp_id,
                name AS emp_name,
                department AS dept,
            FROM employees
            """);
        assertEquals(6, result.getRowCount());
        assertEquals(3, result.getColumnCount());
        assertEquals("EMP_ID", result.getColumns().get(0).getName());
        assertEquals("EMP_NAME", result.getColumns().get(1).getName());
        assertEquals("DEPT", result.getColumns().get(2).getName());
        assertEquals("1|Alice|Engineering ;; 2|Bob|Sales ;; 3|Charlie|Engineering ;; 4|Diana|Sales ;;"
            + " 5|Eve|Engineering ;; 6|Frank|HR",
            rowsInAnyOrder(result));
    }

    @Test
    public void testSelectWithTrailingCommaAndExpressions() {
        final ResultSet result = engine.executeQuery("""
            SELECT
                name,
                salary * 12 AS annual_salary,
                age + 1 AS next_year_age,
            FROM employees
            """);
        assertEquals(6, result.getRowCount());
        assertEquals(3, result.getColumnCount());
        assertEquals("Alice|1080000|31 ;; Bob|840000|36 ;; Charlie|1140000|29 ;; Diana|900000|33 ;; Eve|1020000|30 ;;"
            + " Frank|780000|41",
            rowsInAnyOrder(result));
    }
}
