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

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Thread-safe, bounded LRU cache for parse trees keyed by their source text. Parsing is expensive and
 * many statements/expressions repeat — a correlated subquery re-evaluated per outer row, or an operator
 * re-parsing the same predicate across rows — so memoizing by text is a large win. Caching <em>every</em>
 * distinct text, however, is an unbounded leak: a bulk load issuing thousands of distinct multi-row
 * INSERTs, or a sweep of distinct-literal predicates (the engine has no prepared statements), would
 * otherwise retain every parse tree forever — and ANTLR trees run on the order of 100x their source text.
 *
 * <p>This caps the entry count, evicting the least-recently-used entry, so a genuinely hot entry accessed
 * every row survives the loop while one-off statements age out.
 *
 * <p>A key longer than {@code maxKeyLength} is kept apart, in a second LRU bounded by the total length of its keys
 * rather than by their count, so a few large texts (a multi-row INSERT, generated SQL) parse once however many
 * consumers of one request ask for them, without ever displacing the many small entries; a key longer than that whole
 * budget is not kept. With no budget, a key over {@code maxKeyLength} is never kept. Access is synchronized, but a
 * cache lookup is cheap relative to the parse it avoids, so the shared monitor is not a meaningful contention point.
 */
public final class BoundedParseCache<V> {

    private final int maxKeyLength;
    private final Map<String, V> entries;
    private final long largeBudget;
    private final Map<String, V> large;
    private long largeLength;

    /**
     * @param capacity     the most entries kept
     * @param maxKeyLength the longest key kept
     */
    public BoundedParseCache(final int capacity, final int maxKeyLength) {
        this(capacity, maxKeyLength, 0L);
    }

    /**
     * @param capacity     the most entries of keys up to {@code maxKeyLength} kept
     * @param maxKeyLength the longest key kept among the counted entries
     * @param largeBudget  the most characters the keys longer than {@code maxKeyLength} hold together
     */
    public BoundedParseCache(final int capacity, final int maxKeyLength, final long largeBudget) {
        this.maxKeyLength = maxKeyLength;
        this.entries = new LinkedHashMap<String, V>(capacity * 2, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<String, V> eldest) {
                return size() > capacity;
            }
        };
        this.largeBudget = largeBudget;
        this.large = new LinkedHashMap<String, V>(16, 0.75f, true);
    }

    /**
     * @param key the key
     * @return the value kept for it, or null
     */
    public synchronized V get(final String key) {
        return key.length() <= maxKeyLength ? entries.get(key) : large.get(key);
    }

    /**
     * Keeps a value, unless its key is too long to keep.
     *
     * @param key   the key
     * @param value the value
     */
    public synchronized void put(final String key, final V value) {
        if (key.length() <= maxKeyLength) {
            entries.put(key, value);
            return;
        }
        if (key.length() > largeBudget) {
            return;
        }
        if (large.put(key, value) == null) {
            largeLength += key.length();
        }
        // The key just kept is the youngest and fits the budget alone, so the eldest go before it does.
        final Iterator<Map.Entry<String, V>> eldest = large.entrySet().iterator();
        while (largeLength > largeBudget && eldest.hasNext()) {
            final String evicted = eldest.next().getKey();
            eldest.remove();
            largeLength -= evicted.length();
        }
    }

    /**
     * Forgets the value kept for a key, if any.
     *
     * @param key the key
     */
    public synchronized void remove(final String key) {
        if (key.length() <= maxKeyLength) {
            entries.remove(key);
        } else if (large.remove(key) != null) {
            largeLength -= key.length();
        }
    }
}
