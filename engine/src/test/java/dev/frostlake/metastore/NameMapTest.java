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

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A name map answers a lookup in another case through its folded index exactly as a scan of every key would: the
 * one stored key that matches ignoring case, or the name itself when none or several do; and it stays right
 * through additions, removals and changes made past the index.
 */
public class NameMapTest {

    @Test
    public void resolvesTheOneKeyMatchingIgnoringCase() {
        final NameMap<Integer> map = new NameMap<>();
        map.put("ORDERS", 1);
        map.put("Mixed", 2);
        assertEquals("ORDERS", NameKeys.keyFor(map, "orders"));
        assertEquals("Mixed", NameKeys.keyFor(map, "MIXED"));
        assertEquals("ORDERS", NameKeys.keyFor(map, "ORDERS"));
        assertEquals("missing", NameKeys.keyFor(map, "missing"));
    }

    @Test
    public void twoKeysDifferingOnlyInCaseAnswerNeither() {
        final NameMap<Integer> map = new NameMap<>();
        map.put("abc", 1);
        map.put("ABC", 2);
        assertEquals("Abc", NameKeys.keyFor(map, "Abc"));
        map.remove("abc");
        assertEquals("ABC", NameKeys.keyFor(map, "Abc"));
    }

    @Test
    public void followsRemovalsAndClear() {
        final NameMap<Integer> map = new NameMap<>();
        map.putIfAbsent("T1", 1);
        map.remove("T1", 1);
        assertEquals("t1", NameKeys.keyFor(map, "t1"));
        final Map<String, Integer> more = new HashMap<>();
        more.put("T2", 2);
        map.putAll(more);
        assertEquals("T2", NameKeys.keyFor(map, "t2"));
        map.clear();
        assertEquals("t2", NameKeys.keyFor(map, "t2"));
    }

    @Test
    public void changesPastTheIndexAreCaught() {
        final NameMap<Integer> map = new NameMap<>();
        map.put("A1", 1);
        map.keySet().remove("A1");
        assertEquals("a1", NameKeys.keyFor(map, "a1"));
        map.keySet(2).add("B1");
        assertEquals("B1", NameKeys.keyFor(map, "b1"));
    }

    @Test
    public void agreesWithAPlainScan() {
        final NameMap<Integer> indexed = new NameMap<>();
        final Map<String, Integer> plain = new HashMap<>();
        final String[] keys = {"straße", "STRASSE", "İd", "id", "µ", "Μ", "x𐐀", "X𐐨"};
        for (int i = 0; i < keys.length; i++) {
            indexed.put(keys[i], i);
            plain.put(keys[i], i);
        }
        final String[] probes = {"STRAßE", "strasse", "İD", "ID", "μ", "µ", "X𐐀", "x𐐨"};
        for (final String probe : probes) {
            assertEquals(NameKeys.keyFor(plain, probe), NameKeys.keyFor(indexed, probe), probe);
        }
    }
}
