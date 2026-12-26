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

package dev.frostlake.storage;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Where rows went that a checkpoint wrote again: by their former place, which stands for the row itself, so that every
 * list that holds a row finds it at one place, and what is read back holds it as one object as before.
 */
public final class MovedPlaces {

    private static final long NONE = -1L;

    private final Map<Long, long[]> frames = new HashMap<Long, long[]>();

    /**
     * Where a row went.
     *
     * @param former its former place
     * @return its place now, or a negative number where it was not written again
     */
    public long of(final long former) {
        final long[] frame = frames.get(Long.valueOf(WrittenChunk.frameOf(former)));
        return frame == null ? NONE : frame[WrittenChunk.positionOf(former)];
    }

    /**
     * Notes where a row went.
     *
     * @param former its former place
     * @param now    its place now
     */
    public void put(final long former, final long now) {
        final Long number = Long.valueOf(WrittenChunk.frameOf(former));
        long[] frame = frames.get(number);
        if (frame == null) {
            frame = new long[WrittenChunk.FRAME_ROWS];
            Arrays.fill(frame, NONE);
            frames.put(number, frame);
        }
        frame[WrittenChunk.positionOf(former)] = now;
    }
}
