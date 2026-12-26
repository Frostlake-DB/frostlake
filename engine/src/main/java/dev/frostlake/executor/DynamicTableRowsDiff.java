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

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * What changed between the rows two refreshes of a dynamic table hold, told by the rows themselves: a refresh keeps
 * a row it did not change as the list the refresh before held (see {@link DynamicTableRefreshRecorder}). The rows
 * both hold from their first row on and up to their last are skipped; between them a row of the later refresh that
 * the earlier one holds further on is the same row, and every other row came or went. A row that moved is one that
 * went and came.
 */
final class DynamicTableRowsDiff {

    private DynamicTableRowsDiff() {
    }

    /**
     * The changes from one refresh's rows to a later refresh's.
     *
     * @param before the earlier rows
     * @param now    the later rows
     * @return the places of the rows that went, in the earlier rows and rising, then the places of the rows that
     *         came, in the later rows and rising
     */
    static int[][] between(final List<List<Object>> before, final List<List<Object>> now) {
        final int oldSize = before.size();
        final int newSize = now.size();
        int from = 0;
        while (from < oldSize && from < newSize && before.get(from) == now.get(from)) {
            from++;
        }
        int tail = 0;
        while (tail < oldSize - from && tail < newSize - from
                && before.get(oldSize - 1 - tail) == now.get(newSize - 1 - tail)) {
            tail++;
        }
        final int oldTo = oldSize - tail;
        final int newTo = newSize - tail;
        // Where the earlier refresh holds each row between, the first place first; a list held twice chains on.
        final Map<List<Object>, Integer> firstAt = new IdentityHashMap<>();
        final int[] nextSame = new int[oldTo - from];
        for (int place = oldTo - 1; place >= from; place--) {
            final Integer later = firstAt.put(before.get(place), Integer.valueOf(place));
            nextSame[place - from] = later == null ? -1 : later.intValue();
        }
        final boolean[] stays = new boolean[oldTo - from];
        int[] added = new int[16];
        int addedCount = 0;
        int lastKept = from - 1;
        for (int place = from; place < newTo; place++) {
            final List<Object> row = now.get(place);
            final Integer first = firstAt.get(row);
            int held = first == null ? -1 : first.intValue();
            while (held >= 0 && held <= lastKept) {
                held = nextSame[held - from];
            }
            if (held < 0) {
                if (first != null) {
                    firstAt.remove(row);
                }
                if (addedCount == added.length) {
                    added = Arrays.copyOf(added, addedCount * 2);
                }
                added[addedCount++] = place;
                continue;
            }
            stays[held - from] = true;
            lastKept = held;
            final int next = nextSame[held - from];
            if (next < 0) {
                firstAt.remove(row);
            } else {
                firstAt.put(row, Integer.valueOf(next));
            }
        }
        int removedCount = 0;
        for (final boolean stay : stays) {
            removedCount += stay ? 0 : 1;
        }
        final int[] removed = new int[removedCount];
        int at = 0;
        for (int i = 0; i < stays.length; i++) {
            if (!stays[i]) {
                removed[at++] = from + i;
            }
        }
        return new int[][] {removed, Arrays.copyOf(added, addedCount)};
    }
}
