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

/** A set of row hashes, asked once for each row a dynamic table holds: plain numbers in one array, nothing boxed. */
final class RefreshHashSet {

    /** A bit for each hash held, by some of its bits: most hashes asked about are told apart by it alone. */
    private final long[] marks;
    private final int[] slots;
    private final boolean[] used;
    private final int mask;

    /**
     * @param expected how many hashes the set will take at most
     */
    RefreshHashSet(final int expected) {
        int size = 16;
        while (size < expected * 2) {
            size <<= 1;
        }
        marks = new long[Math.min(1 << 20, Math.max(1024, size >> 2))];
        slots = new int[size];
        used = new boolean[size];
        mask = size - 1;
    }

    void add(final int hash) {
        final int spread = spread(hash);
        marks[spread >>> 6 & marks.length - 1] |= 1L << spread;
        int at = spread(hash) & mask;
        while (used[at]) {
            if (slots[at] == hash) {
                return;
            }
            at = (at + 1) & mask;
        }
        used[at] = true;
        slots[at] = hash;
    }

    boolean contains(final int hash) {
        final int spread = spread(hash);
        if ((marks[spread >>> 6 & marks.length - 1] & 1L << spread) == 0) {
            return false;
        }
        int at = spread(hash) & mask;
        while (used[at]) {
            if (slots[at] == hash) {
                return true;
            }
            at = (at + 1) & mask;
        }
        return false;
    }

    private static int spread(final int hash) {
        return hash ^ (hash >>> 16);
    }
}
