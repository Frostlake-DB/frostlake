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

package dev.frostlake.executor.expressions;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * A map that compares its keys by identity, as {@link IdentityHashMap} does, and makes its table only when the first
 * entry is put. An expression evaluator keeps many such maps and is made for nearly every evaluation, while most of its
 * maps are never written: an identity map's table is made at once, 64 slots.
 *
 * @param <K> the keys
 * @param <V> the values
 */
public final class LazyIdentityMap<K, V> extends AbstractMap<K, V> {

    private IdentityHashMap<K, V> entries;

    private IdentityHashMap<K, V> made() {
        if (entries == null) {
            entries = new IdentityHashMap<K, V>();
        }
        return entries;
    }

    @Override
    public V get(final Object key) {
        return entries == null ? null : entries.get(key);
    }

    @Override
    public boolean containsKey(final Object key) {
        return entries != null && entries.containsKey(key);
    }

    @Override
    public boolean containsValue(final Object value) {
        return entries != null && entries.containsValue(value);
    }

    @Override
    public V put(final K key, final V value) {
        return made().put(key, value);
    }

    @Override
    public void putAll(final Map<? extends K, ? extends V> all) {
        if (!all.isEmpty()) {
            made().putAll(all);
        }
    }

    @Override
    public V remove(final Object key) {
        return entries == null ? null : entries.remove(key);
    }

    @Override
    public void clear() {
        if (entries != null) {
            entries.clear();
        }
    }

    @Override
    public int size() {
        return entries == null ? 0 : entries.size();
    }

    @Override
    public boolean isEmpty() {
        return entries == null || entries.isEmpty();
    }

    /** The entries as they are when read, before the table is made and after. */
    @Override
    public Set<Map.Entry<K, V>> entrySet() {
        return new AbstractSet<Map.Entry<K, V>>() {
            @Override
            public Iterator<Map.Entry<K, V>> iterator() {
                return entries == null ? Collections.<Map.Entry<K, V>>emptyIterator() : entries.entrySet().iterator();
            }

            @Override
            public int size() {
                return LazyIdentityMap.this.size();
            }
        };
    }
}
