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

package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for LET with CURSOR declaration
 * LET cursor_name CURSOR FOR SELECT...
 */
public class LetCursorTest extends BaseDatabaseTest {
    private static final Logger logger = LoggerFactory.getLogger(LetCursorTest.class);

    @Override
    protected void setupTest() {
        logger.info("DatabaseEngine initialized for LET CURSOR tests");
    }

    /** What a block returns, as text. */
    private String returned(final String block) {
        return String.valueOf(engine.executeQuery(block).getRows().get(0).getValue(0));
    }

    @Test
    public void testLetCursorBasic() {
        logger.info("Testing basic LET CURSOR");

        engine.execute("CREATE TABLE users (id INTEGER, name VARCHAR)");
        engine.execute("INSERT INTO users VALUES (1, 'Alice')");
        engine.execute("INSERT INTO users VALUES (2, 'Bob')");

        assertEquals("3", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out INTEGER DEFAULT 0;
            BEGIN
                LET cur CURSOR FOR SELECT id, name FROM users;
                FOR rec IN cur DO
                    out := out + rec.id;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("Basic LET CURSOR works correctly");
    }

    @Test
    public void testLetCursorWithWhereClause() {
        logger.info("Testing LET CURSOR with WHERE clause");

        engine.execute("CREATE TABLE products (id INTEGER, name VARCHAR, price INTEGER)");
        engine.execute("INSERT INTO products VALUES (1, 'Widget', 100)");
        engine.execute("INSERT INTO products VALUES (2, 'Gadget', 200)");

        assertEquals("3", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out INTEGER DEFAULT 0;
            BEGIN
                LET cur CURSOR FOR SELECT id, name FROM products WHERE price > 50;
                FOR rec IN cur DO
                    out := out + rec.id;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with WHERE clause works correctly");
    }

    @Test
    public void testLetCursorWithForLoop() {
        logger.info("Testing LET CURSOR with FOR loop");

        engine.execute("CREATE TABLE items (id INTEGER, name VARCHAR)");
        engine.execute("INSERT INTO items VALUES (1, 'Item1')");
        engine.execute("INSERT INTO items VALUES (2, 'Item2')");

        assertEquals("Item1,Item2", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE result ARRAY DEFAULT [];
            BEGIN
                LET cur CURSOR FOR SELECT id, name FROM items;
                FOR rec IN cur DO
                    result := ARRAY_APPEND(result, rec.name);
                END FOR;
                RETURN ARRAY_TO_STRING(ARRAY_SORT(result), ',');
            END;
            $$;
            """));

        logger.info("LET CURSOR with FOR loop works correctly");
    }

    @Test
    public void testLetCursorMultipleCursors() {
        logger.info("Testing multiple LET CURSOR declarations");

        engine.execute("CREATE TABLE users (id INTEGER, name VARCHAR)");
        engine.execute("CREATE TABLE products (id INTEGER, name VARCHAR)");
        engine.execute("INSERT INTO users VALUES (1, 'Alice')");
        engine.execute("INSERT INTO products VALUES (1, 'Widget')");

        assertEquals("11", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out INTEGER DEFAULT 0;
            BEGIN
                LET cur1 CURSOR FOR SELECT id, name FROM users;
                LET cur2 CURSOR FOR SELECT id, name FROM products;
                FOR rec IN cur1 DO
                    out := out + rec.id;
                END FOR;
                FOR rec IN cur2 DO
                    out := out + 10 * rec.id;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("Multiple LET CURSOR declarations work correctly");
    }

    @Test
    public void testLetCursorWithJoin() {
        logger.info("Testing LET CURSOR with JOIN");

        engine.execute("CREATE TABLE orders (id INTEGER, user_id INTEGER)");
        engine.execute("CREATE TABLE users (id INTEGER, name VARCHAR)");
        engine.execute("INSERT INTO users VALUES (1, 'Alice')");
        engine.execute("INSERT INTO orders VALUES (100, 1)");

        assertEquals("100 Alice", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out VARCHAR DEFAULT '';
            BEGIN
                LET cur CURSOR FOR
                    SELECT o.id, u.name
                    FROM orders o
                    JOIN users u ON o.user_id = u.id;
                FOR rec IN cur DO
                    out := out || rec.id || ' ' || rec.name;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with JOIN works correctly");
    }

    @Test
    public void testLetCursorWithOrderBy() {
        logger.info("Testing LET CURSOR with ORDER BY");

        engine.execute("CREATE TABLE scores (id INTEGER, score INTEGER)");
        engine.execute("INSERT INTO scores VALUES (1, 100)");
        engine.execute("INSERT INTO scores VALUES (2, 200)");

        assertEquals("2,1,", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out VARCHAR DEFAULT '';
            BEGIN
                LET cur CURSOR FOR SELECT id, score FROM scores ORDER BY score DESC;
                FOR rec IN cur DO
                    out := out || rec.id || ',';
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with ORDER BY works correctly");
    }

    @Test
    public void testLetCursorWithGroupBy() {
        logger.info("Testing LET CURSOR with GROUP BY");

        engine.execute("CREATE TABLE sales (product VARCHAR, amount INTEGER)");
        engine.execute("INSERT INTO sales VALUES ('Widget', 100)");
        engine.execute("INSERT INTO sales VALUES ('Widget', 200)");

        assertEquals("Widget 300", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out VARCHAR DEFAULT '';
            BEGIN
                LET cur CURSOR FOR
                    SELECT product, SUM(amount) as total
                    FROM sales
                    GROUP BY product;
                FOR rec IN cur DO
                    out := out || rec.product || ' ' || rec.total;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with GROUP BY works correctly");
    }

    @Test
    public void testLetCursorWithLimit() {
        logger.info("Testing LET CURSOR with LIMIT");

        engine.execute("CREATE TABLE data (id INTEGER)");
        engine.execute("INSERT INTO data VALUES (1)");
        engine.execute("INSERT INTO data VALUES (2)");
        engine.execute("INSERT INTO data VALUES (3)");

        assertEquals("2", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out INTEGER DEFAULT 0;
            BEGIN
                LET cur CURSOR FOR SELECT id FROM data LIMIT 2;
                FOR rec IN cur DO
                    out := out + 1;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with LIMIT works correctly");
    }

    @Test
    public void testLetCursorInInformationSchema() {
        logger.info("Testing LET CURSOR with information_schema query");

        engine.execute("CREATE TABLE test_table (id INTEGER, name VARCHAR)");

        assertEquals("TEST_TABLE", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out VARCHAR DEFAULT '';
            BEGIN
                LET cur CURSOR FOR
                    SELECT table_name
                    FROM information_schema.tables
                    WHERE table_schema = 'TEST_SCHEMA';
                FOR rec IN cur DO
                    out := out || rec.table_name;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with information_schema query works correctly");
    }

    @Test
    public void testLetCursorWithTableConstraints() {
        logger.info("Testing LET CURSOR with table_constraints query");

        engine.execute("CREATE SCHEMA BASE");
        engine.execute("CREATE TABLE base.test_table (id INTEGER PRIMARY KEY)");

        assertEquals("TEST_TABLE", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out VARCHAR DEFAULT '';
            BEGIN
                LET cur CURSOR FOR
                    SELECT constraint_name, table_schema, table_name
                    FROM information_schema.table_constraints
                    WHERE table_schema = 'BASE';
                FOR rec IN cur DO
                    out := out || rec.table_name;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with table_constraints query works correctly");
    }

    @Test
    public void testLetCursorMixedWithLetVariable() {
        logger.info("Testing LET CURSOR mixed with LET variable declarations");

        engine.execute("CREATE TABLE items (id INTEGER)");
        engine.execute("INSERT INTO items VALUES (1)");

        assertEquals("start 0 11", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out INTEGER DEFAULT 0;
                    result VARCHAR DEFAULT 'start';
            BEGIN
                LET count INTEGER := 0;
                LET cur CURSOR FOR SELECT id FROM items;
                LET total INTEGER := 10;
                FOR rec IN cur DO
                    out := out + rec.id;
                END FOR;
                RETURN result || ' ' || count || ' ' || (out + total);
            END;
            $$;
            """));

        logger.info("LET CURSOR mixed with LET variable declarations works correctly");
    }

    @Test
    public void testLetCursorWithSubquery() {
        logger.info("Testing LET CURSOR with subquery");

        engine.execute("CREATE TABLE numbers (value INTEGER)");
        engine.execute("INSERT INTO numbers VALUES (1)");
        engine.execute("INSERT INTO numbers VALUES (2)");

        assertEquals("6", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out INTEGER DEFAULT 0;
            BEGIN
                LET cur CURSOR FOR
                    SELECT value FROM (
                        SELECT value * 2 as value FROM numbers
                    );
                FOR rec IN cur DO
                    out := out + rec.value;
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with subquery works correctly");
    }

    @Test
    public void testLetCursorWithComplexQuery() {
        logger.info("Testing LET CURSOR with complex query");

        engine.execute("CREATE TABLE orders (id INTEGER, amount INTEGER, status VARCHAR)");
        engine.execute("INSERT INTO orders VALUES (1, 100, 'active')");
        engine.execute("INSERT INTO orders VALUES (2, 200, 'active')");

        assertEquals("2,1,", returned("""
            EXECUTE IMMEDIATE $$
            DECLARE out VARCHAR DEFAULT '';
            BEGIN
                LET cur CURSOR FOR
                    SELECT id, amount
                    FROM orders
                    WHERE status = 'active'
                        AND amount > 50
                    ORDER BY amount DESC
                    LIMIT 10;
                FOR rec IN cur DO
                    out := out || rec.id || ',';
                END FOR;
                RETURN out;
            END;
            $$;
            """));

        logger.info("LET CURSOR with complex query works correctly");
    }
}
