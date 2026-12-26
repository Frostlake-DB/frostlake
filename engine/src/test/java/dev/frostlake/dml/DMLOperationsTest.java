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

package dev.frostlake.dml;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * INSERT / UPDATE / DELETE and their combinations, asserted through query results alone, so every
 * check runs against whichever engine executed the DML — embedded or live. Transactions use the
 * SQL surface (BEGIN / COMMIT / ROLLBACK), never the engine's Java transaction API.
 */
public class DMLOperationsTest extends BaseDatabaseTest {

    // ==================== COMBINED OPERATIONS ====================

    @Test
    public void testInsertUpdateDelete() {
        engine.execute("CREATE TABLE users (id INTEGER, name VARCHAR, age INTEGER)");

        // Insert
        engine.execute("INSERT INTO users VALUES (1, 'Alice', 30), (2, 'Bob', 25)");
        ResultSet result = engine.executeQuery("SELECT * FROM users");
        assertEquals(2, result.getRowCount());

        // Update
        engine.execute("UPDATE users SET age = 31 WHERE id = 1");
        result = engine.executeQuery("SELECT * FROM users WHERE id = 1");
        assertEquals(31L, result.getRows().get(0).getValue(2));

        // Delete
        engine.execute("DELETE FROM users WHERE id = 2");
        result = engine.executeQuery("SELECT * FROM users");
        assertEquals(1, result.getRowCount());
        assertEquals("Alice", result.getRows().get(0).getValue(1));
        assertEquals(31L, result.getRows().get(0).getValue(2));
    }

    @Test
    public void testBulkOperations() {
        engine.execute("CREATE TABLE products (id INTEGER, name VARCHAR, price INTEGER, stock INTEGER)");

        // Bulk insert
        engine.execute("""
            INSERT INTO products VALUES
            (1, 'Widget', 100, 50),
            (2, 'Gadget', 200, 30),
            (3, 'Doohickey', 150, 20),
            (4, 'Thingamajig', 175, 40)
            """);

        // Bulk update - Update products with price < 150 to 120
        engine.execute("UPDATE products SET price = 120 WHERE price < 150");

        // Verify updates - Should have Widget (was 100) and Doohickey (was 150, but 150 < 150 is false)
        ResultSet result = engine.executeQuery("SELECT * FROM products WHERE price = 120");
        assertEquals(1, result.getRowCount()); // Only Widget matches

        // Bulk delete - delete stock < 35 (Gadget=30, Doohickey=20)
        engine.execute("DELETE FROM products WHERE stock < 35");

        result = engine.executeQuery("SELECT name, price FROM products ORDER BY id");
        assertEquals(2, result.getRowCount()); // Widget and Thingamajig remain
        assertEquals("Widget", result.getRows().get(0).getValue(0));
        assertEquals(120L, ((Number) result.getRows().get(0).getValue(1)).longValue());
        assertEquals("Thingamajig", result.getRows().get(1).getValue(0));
        assertEquals(175L, ((Number) result.getRows().get(1).getValue(1)).longValue());
    }

    @Test
    public void testTransactionalDML() {
        engine.execute("CREATE TABLE users (id INTEGER, name VARCHAR)");

        engine.execute("BEGIN");
        engine.execute("INSERT INTO users VALUES (1, 'Alice')");
        engine.execute("INSERT INTO users VALUES (2, 'Bob')");
        engine.execute("COMMIT");

        ResultSet result = engine.executeQuery("SELECT * FROM users");
        assertEquals(2, result.getRowCount());

        // Rollback must undo the DELETE — both rows remain.
        engine.execute("BEGIN");
        engine.execute("DELETE FROM users WHERE id = 1");
        engine.execute("ROLLBACK");
        result = engine.executeQuery("SELECT id FROM users ORDER BY id");
        assertEquals(2, result.getRowCount());
        assertEquals(1L, ((Number) result.getRows().get(0).getValue(0)).longValue());
        assertEquals(2L, ((Number) result.getRows().get(1).getValue(0)).longValue());
    }
}
