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

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for WHERE clause in SELECT queries
 */
public class WhereClauseTest extends BaseDatabaseTest {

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

        engine.execute("INSERT INTO employees VALUES (1, 'Alice', 'Engineering', 90000, 30)");
        engine.execute("INSERT INTO employees VALUES (2, 'Bob', 'Sales', 70000, 35)");
        engine.execute("INSERT INTO employees VALUES (3, 'Charlie', 'Engineering', 95000, 28)");
        engine.execute("INSERT INTO employees VALUES (4, 'Diana', 'Sales', 75000, 32)");
        engine.execute("INSERT INTO employees VALUES (5, 'Eve', 'Engineering', 85000, 29)");
        engine.execute("INSERT INTO employees VALUES (6, 'Frank', 'HR', 65000, 40)");
    }

    @Test
    public void testWhereEquals() {
        assertEquals("1|3|5", ids("SELECT id FROM employees WHERE department = 'Engineering' ORDER BY id"));
    }

    @Test
    public void testWhereGreaterThan() {
        // Eve earns exactly 85000, so a strict comparison leaves her out.
        assertEquals("1|3", ids("SELECT id FROM employees WHERE salary > 85000 ORDER BY id"));
    }

    @Test
    public void testWhereLessThanOrEqual() {
        // Alice is exactly 30, so the inclusive comparison keeps her.
        assertEquals("1|3|5", ids("SELECT id FROM employees WHERE age <= 30 ORDER BY id"));
    }

    @Test
    public void testWhereAnd() {
        // Either predicate alone keeps a second row: Diana for the department, Frank for the age.
        assertEquals("2", ids("SELECT id FROM employees WHERE department = 'Sales' AND age > 32 ORDER BY id"));
    }

    @Test
    public void testWhereOr() {
        // Each disjunct contributes its own row: Frank by department, Charlie by age.
        assertEquals("3|6", ids("SELECT id FROM employees WHERE department = 'HR' OR age < 29 ORDER BY id"));
    }

    @Test
    public void testWhereNotEqual() {
        assertEquals("2|4|6", ids("SELECT id FROM employees WHERE department <> 'Engineering' ORDER BY id"));
    }

    @Test
    public void testWhereComplexCondition() {
        assertEquals("1|3|4|5|6", ids(
            "SELECT id FROM employees WHERE (salary > 70000 AND age < 35) OR department = 'HR' ORDER BY id"
        ));
    }

    @Test
    public void testWhereWithOrderBy() {
        final ResultSet result = engine.executeQuery(
            "SELECT salary FROM employees WHERE salary > 70000 ORDER BY salary DESC"
        );
        final StringBuilder salaries = new StringBuilder();
        for (final Row row : result.getRows()) {
            if (salaries.length() > 0) {
                salaries.append('|');
            }
            salaries.append(row.getValue(0));
        }
        assertEquals("95000|90000|85000|75000", salaries.toString());
    }

    private String ids(final String sql) {
        final ResultSet result = engine.executeQuery(sql);
        final StringBuilder joined = new StringBuilder();
        for (final Row row : result.getRows()) {
            if (joined.length() > 0) {
                joined.append('|');
            }
            joined.append(row.getValue(0));
        }
        return joined.toString();
    }
}
