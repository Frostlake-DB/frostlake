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

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link LazyIdentityMap} answers as an identity map does, before its first entry and after. */
public class LazyIdentityMapTest {

    @Test
    public void anEmptyMapAnswersReads() {
        final Map<String, Integer> map = new LazyIdentityMap<String, Integer>();
        assertTrue(map.isEmpty());
        assertEquals(0, map.size());
        assertNull(map.get("a"));
        assertFalse(map.containsKey("a"));
        assertFalse(map.containsValue(1));
        assertNull(map.remove("a"));
        map.clear();
        map.putAll(Collections.<String, Integer>emptyMap());
        assertFalse(map.entrySet().iterator().hasNext());
        assertTrue(map.keySet().isEmpty());
    }

    @Test
    public void keysAreComparedByIdentity() {
        final Map<String, Integer> map = new LazyIdentityMap<String, Integer>();
        final String one = new String("k");
        final String two = new String("k");
        map.put(one, 1);
        assertEquals(Integer.valueOf(1), map.get(one));
        assertNull(map.get(two));
        map.put(two, 2);
        assertEquals(2, map.size());
        assertEquals(Integer.valueOf(1), map.remove(one));
        assertEquals(1, map.size());
        assertNull(map.putIfAbsent(one, 7));
        assertEquals(Integer.valueOf(7), map.putIfAbsent(one, 8));
        assertEquals(Integer.valueOf(2), map.getOrDefault(two, 9));
    }

    @Test
    public void aViewTakenBeforeTheFirstEntrySeesItAfter() {
        final Map<String, Integer> map = new LazyIdentityMap<String, Integer>();
        final Set<String> keys = map.keySet();
        final Set<Map.Entry<String, Integer>> entries = map.entrySet();
        map.put("a", 1);
        assertEquals(1, keys.size());
        assertTrue(keys.contains("a"));
        final Iterator<Map.Entry<String, Integer>> walk = entries.iterator();
        assertEquals("a", walk.next().getKey());
        walk.remove();
        assertTrue(map.isEmpty());
    }
}
