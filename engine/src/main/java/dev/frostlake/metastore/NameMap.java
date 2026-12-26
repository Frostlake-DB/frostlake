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

package dev.frostlake.metastore;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A catalog map keyed by stored object names that also indexes its keys by their case-folded spelling, so
 * {@link NameKeys#keyFor} answers a name that matches no stored key exactly without walking every key.
 * Keys added or removed through {@code put}, {@code putIfAbsent}, {@code putAll}, {@code remove} and
 * {@code clear} keep the index current; any other change (a view's removal, a compute) is caught by the
 * entry count and the index is rebuilt on the next lookup.
 *
 * @param <V> the stored object type
 */
public final class NameMap<V> extends ConcurrentHashMap<String, V> {

    private static final long serialVersionUID = 1L;

    /**
     * Folded spelling to the stored keys that fold to it, made with the first key so that a map nothing was ever
     * put in stays as small as a plain concurrent map; guarded by this map's monitor.
     */
    private transient Map<String, Set<String>> folded;

    /** How many keys {@link #folded} holds; guarded by this map's monitor. */
    private transient int indexed;

    public NameMap() {
        super();
    }

    @Override
    public V put(final String key, final V value) {
        synchronized (this) {
            final V previous = super.put(key, value);
            if (previous == null) {
                index(key);
            }
            return previous;
        }
    }

    @Override
    public V putIfAbsent(final String key, final V value) {
        synchronized (this) {
            final V previous = super.putIfAbsent(key, value);
            if (previous == null) {
                index(key);
            }
            return previous;
        }
    }

    @Override
    public void putAll(final Map<? extends String, ? extends V> map) {
        for (final Map.Entry<? extends String, ? extends V> entry : map.entrySet()) {
            put(entry.getKey(), entry.getValue());
        }
    }

    @Override
    public V remove(final Object key) {
        synchronized (this) {
            final V previous = super.remove(key);
            if (previous != null) {
                unindex((String) key);
            }
            return previous;
        }
    }

    @Override
    public boolean remove(final Object key, final Object value) {
        synchronized (this) {
            final boolean removed = super.remove(key, value);
            if (removed) {
                unindex((String) key);
            }
            return removed;
        }
    }

    @Override
    public void clear() {
        synchronized (this) {
            super.clear();
            folded = null;
            indexed = 0;
        }
    }

    /**
     * The one stored key that matches the name ignoring case, or the name itself when none or several do.
     *
     * @param name the name as the caller spells it
     * @return the stored key, or the name itself
     */
    String storedKeyFor(final String name) {
        synchronized (this) {
            if (indexed != size()) {
                rebuild();
            }
            final Set<String> candidates = folded == null ? null : folded.get(fold(name));
            if (candidates == null) {
                return name;
            }
            String found = null;
            for (final String key : candidates) {
                if (key.equalsIgnoreCase(name)) {
                    if (found != null) {
                        return name;
                    }
                    found = key;
                }
            }
            return found != null ? found : name;
        }
    }

    private void index(final String key) {
        if (folded == null) {
            folded = new HashMap<>();
        }
        final String fold = fold(key);
        Set<String> keys = folded.get(fold);
        if (keys == null) {
            keys = new LinkedHashSet<>();
            folded.put(fold, keys);
        }
        if (keys.add(key)) {
            indexed++;
        }
    }

    private void unindex(final String key) {
        if (folded == null) {
            return;
        }
        final String fold = fold(key);
        final Set<String> keys = folded.get(fold);
        if (keys != null && keys.remove(key)) {
            indexed--;
            if (keys.isEmpty()) {
                folded.remove(fold);
            }
        }
    }

    private void rebuild() {
        folded = null;
        indexed = 0;
        for (final String key : keySet()) {
            index(key);
        }
    }

    /**
     * The spelling two names share exactly when {@link String#equalsIgnoreCase} matches them: each code point
     * upper-cased, then lower-cased.
     */
    private static String fold(final String name) {
        final StringBuilder out = new StringBuilder(name.length());
        int i = 0;
        while (i < name.length()) {
            final int codePoint = name.codePointAt(i);
            out.appendCodePoint(Character.toLowerCase(Character.toUpperCase(codePoint)));
            i += Character.charCount(codePoint);
        }
        return out.toString();
    }
}
