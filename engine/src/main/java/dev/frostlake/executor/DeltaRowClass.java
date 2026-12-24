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

/**
 * The rows of one content a refresh by change touches: where the table holds rows of that content, and which of the
 * rows that come have it. A refresh matches the rows of a content in order, the first read with the first held, so
 * a row that comes or goes may move the rows of its content from one micro-partition to another (see
 * {@link DynamicTableDeltaMerge}).
 */
final class DeltaRowClass {

    private int[] held = new int[2];
    private int heldCount;
    private int[] coming = new int[2];
    private int comingCount;

    /** Notes a place the table holds a row of this content at; the places are noted rising. */
    void hold(final int place) {
        if (heldCount == held.length) {
            held = Arrays.copyOf(held, heldCount * 2);
        }
        held[heldCount++] = place;
    }

    /** Notes a row that comes with this content, by its number among the rows that come; noted rising. */
    void come(final int number) {
        if (comingCount == coming.length) {
            coming = Arrays.copyOf(coming, comingCount * 2);
        }
        coming[comingCount++] = number;
    }

    int heldCount() {
        return heldCount;
    }

    int heldAt(final int index) {
        return held[index];
    }

    int comingCount() {
        return comingCount;
    }

    int comingAt(final int index) {
        return coming[index];
    }
}
