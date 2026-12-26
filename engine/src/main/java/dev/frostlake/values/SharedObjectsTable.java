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

package dev.frostlake.values;

import tools.jackson.databind.JsonNode;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The places of {@link SharedObjects}: a fixed number of them, each read and written as one step, with the count
 * of the parts they hold and of the bytes those parts count.
 */
final class SharedObjectsTable {

    /** The most times a part is counted as found. */
    private static final byte FOUND_MOST = 8;

    private final AtomicReferenceArray<JsonNode> parts;
    /**
     * How often the part in each place was found of late, up to a few times: a count kept without care for two
     * threads that write it at once, as it only tells which of two parts to put out.
     */
    private final byte[] found;
    /** What the part in each place counts in bytes; written by the thread that holds the place's pair. */
    private final int[] counted;
    /** For each pair of places, whether a thread is putting a part into one of them. */
    private final AtomicIntegerArray taking;
    private final AtomicInteger entries = new AtomicInteger();
    private final AtomicLong bytes = new AtomicLong();

    SharedObjectsTable(final int places) {
        this.parts = new AtomicReferenceArray<JsonNode>(places);
        this.found = new byte[places];
        this.counted = new int[places];
        this.taking = new AtomicIntegerArray(places >> 1);
    }

    /** The first of the two places a hash finds its part in; the second is the next one. */
    int placeOf(final int hash) {
        return (hash ^ hash >>> 15 ^ hash >>> 23) & (parts.length() - 1) & ~1;
    }

    JsonNode at(final int place) {
        return parts.get(place);
    }

    /** Notes that the part in a place was found again. */
    void foundAt(final int place) {
        final byte count = found[place];
        if (count < FOUND_MOST) {
            found[place] = (byte) (count + 1);
        }
    }

    /**
     * Which of a hash's two places a new part takes: a free one, else the one whose part was found less often of
     * late, the first of two found alike. The part that stays is counted as found once less, so one that is no
     * longer found is put out in its turn.
     *
     * @param first the first of the two places
     * @return the place
     */
    int placeFor(final int first) {
        final int second = first | 1;
        if (parts.get(first) == null) {
            return first;
        }
        if (parts.get(second) == null) {
            return second;
        }
        final int taken = found[second] < found[first] ? second : first;
        final int stays = taken == first ? second : first;
        if (found[stays] > 0) {
            found[stays]--;
        }
        return taken;
    }

    /**
     * Puts a part into a place, in place of the part there if there is one, unless another thread is putting a part
     * into the same pair of places at this moment: then nothing is put, and nobody waits.
     *
     * @param place the place
     * @param part  the part
     * @param bytes how many bytes the part counts, with all below it
     * @return whether the part was put there
     */
    boolean put(final int place, final JsonNode part, final int bytes) {
        final int pair = place >> 1;
        if (!taking.compareAndSet(pair, 0, 1)) {
            return false;
        }
        try {
            final JsonNode before = parts.get(place);
            final int change = bytes - counted[place];
            counted[place] = bytes;
            found[place] = 0;
            parts.set(place, part);
            if (before == null) {
                entries.incrementAndGet();
            }
            this.bytes.addAndGet(change);
            return true;
        } finally {
            taking.set(pair, 0);
        }
    }

    int entries() {
        return entries.get();
    }

    long bytes() {
        return bytes.get();
    }
}
