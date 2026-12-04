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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

/**
 * A parse cache keeps short keys by count and long keys by the total length of their keys, and a long key never
 * displaces a short one; a statement text over the short-key cap parses once however many consumers ask for it.
 */
public class BoundedParseCacheTest {

    private static String text(final char fill, final int length) {
        final StringBuilder b = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            b.append(fill);
        }
        return b.toString();
    }

    @Test
    public void withoutABudgetALongKeyIsNotKept() {
        final BoundedParseCache<String> cache = new BoundedParseCache<String>(4, 10);
        cache.put("short", "s");
        cache.put(text('a', 11), "a");
        assertEquals("s", cache.get("short"));
        assertNull(cache.get(text('a', 11)));
    }

    @Test
    public void longKeysAreKeptWithinTheirBudgetEldestFirstOut() {
        final BoundedParseCache<String> cache = new BoundedParseCache<String>(2, 10, 100);
        cache.put(text('a', 40), "a");
        cache.put(text('b', 40), "b");
        assertEquals("a", cache.get(text('a', 40)));
        // Over the budget: the least recently used long key goes, here b.
        cache.put(text('c', 40), "c");
        assertNull(cache.get(text('b', 40)));
        assertEquals("a", cache.get(text('a', 40)));
        assertEquals("c", cache.get(text('c', 40)));
        // A key longer than the whole budget is not kept, and evicts nothing.
        cache.put(text('d', 101), "d");
        assertNull(cache.get(text('d', 101)));
        assertEquals("a", cache.get(text('a', 40)));
        // Replacing a key's value counts its length once.
        cache.put(text('c', 40), "c2");
        cache.put(text('e', 20), "e");
        assertEquals("a", cache.get(text('a', 40)));
        assertEquals("c2", cache.get(text('c', 40)));
        assertEquals("e", cache.get(text('e', 20)));
        cache.remove(text('a', 40));
        assertNull(cache.get(text('a', 40)));
        cache.put(text('f', 40), "f");
        assertEquals("c2", cache.get(text('c', 40)));
    }

    @Test
    public void longKeysNeverDisplaceShortOnes() {
        final BoundedParseCache<String> cache = new BoundedParseCache<String>(2, 10, 100);
        cache.put("one", "1");
        cache.put("two", "2");
        for (int i = 0; i < 10; i++) {
            cache.put(text((char) ('a' + i), 60), "long");
        }
        assertEquals("1", cache.get("one"));
        assertEquals("2", cache.get("two"));
    }

    @Test
    public void aStatementOverTheShortKeyCapParsesOnce() {
        final StringBuilder b = new StringBuilder("SELECT 0 AS c0");
        int i = 1;
        while (b.length() < 20000) {
            b.append(", ").append(i).append(" AS c").append(i);
            i++;
        }
        final String sql = b.toString();
        assertSame(QueryExecutor.parsedScriptQuietly(sql), QueryExecutor.parsedScriptQuietly(sql));
    }
}
