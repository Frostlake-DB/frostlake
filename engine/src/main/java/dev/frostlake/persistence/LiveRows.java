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

package dev.frostlake.persistence;

import dev.frostlake.storage.WrittenChunk;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/** Counts how many rows of each frame a checkpoint names, a row that several lists name once. */
final class LiveRows {

    private final Map<Long, BitSet> frames = new HashMap<Long, BitSet>();
    private long number = -1L;
    private BitSet last;

    /**
     * Adds the rows of a chunk.
     *
     * @param runs its runs of places
     */
    void add(final long[] runs) {
        for (int r = 0; r < runs.length; r += 2) {
            final long frame = WrittenChunk.frameOf(runs[r]);
            if (frame != number) {
                number = frame;
                last = frames.get(Long.valueOf(frame));
                if (last == null) {
                    last = new BitSet(WrittenChunk.FRAME_ROWS);
                    frames.put(Long.valueOf(frame), last);
                }
            }
            final int from = WrittenChunk.positionOf(runs[r]);
            last.set(from, from + (int) runs[r + 1]);
        }
    }

    /** How many rows of each frame are named, by the frame's number. */
    Map<Long, Integer> counts() {
        final Map<Long, Integer> counts = new HashMap<Long, Integer>(frames.size() * 2);
        for (final Map.Entry<Long, BitSet> frame : frames.entrySet()) {
            counts.put(frame.getKey(), Integer.valueOf(frame.getValue().cardinality()));
        }
        return counts;
    }
}
