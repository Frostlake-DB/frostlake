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

import java.io.Serializable;
import java.util.Arrays;

/**
 * The places of a chunk's rows on the disk, in the chunk's order: runs of rows that lie one after the other in a frame.
 * A place is the frame's number times {@link #FRAME_ROWS} and the row's position in the frame.
 */
public final class WrittenChunk implements Serializable {

    private static final long serialVersionUID = 1L;

    /** The most rows a frame holds. */
    public static final int FRAME_ROWS = ChunkedList.CHUNK;

    /** Each run: the place it begins at and how many rows it holds. */
    private final long[] runs;

    private WrittenChunk(final long[] runs) {
        this.runs = runs;
    }

    /**
     * The runs of places.
     *
     * @param places each row's place
     * @param count  how many rows there are
     * @return the chunk
     */
    static WrittenChunk of(final long[] places, final int count) {
        long[] runs = new long[2];
        int used = 0;
        for (int i = 0; i < count; i++) {
            if (used > 0 && places[i] == runs[used - 2] + runs[used - 1] && places[i] % FRAME_ROWS != 0) {
                runs[used - 1]++;
                continue;
            }
            if (used == runs.length) {
                runs = Arrays.copyOf(runs, used * 2);
            }
            runs[used] = places[i];
            runs[used + 1] = 1;
            used += 2;
        }
        return new WrittenChunk(Arrays.copyOf(runs, used));
    }

    static WrittenChunk ofRuns(final long[] runs) {
        return new WrittenChunk(runs);
    }

    /** The runs, each the place it begins at and how many rows it holds. */
    public long[] runs() {
        return runs;
    }

    /** Each row's place. */
    public long[] places() {
        return placesOf(runs);
    }

    static long[] placesOf(final long[] runs) {
        int size = 0;
        for (int r = 1; r < runs.length; r += 2) {
            size += (int) runs[r];
        }
        final long[] places = new long[size];
        int next = 0;
        for (int r = 0; r < runs.length; r += 2) {
            for (int i = 0; i < runs[r + 1]; i++) {
                places[next++] = runs[r] + i;
            }
        }
        return places;
    }

    /**
     * The number of the frame a place is in.
     *
     * @param place the place
     * @return the frame's number
     */
    public static long frameOf(final long place) {
        return place / FRAME_ROWS;
    }

    /**
     * A row's position in its frame.
     *
     * @param place the row's place
     * @return the position
     */
    public static int positionOf(final long place) {
        return (int) (place % FRAME_ROWS);
    }
}
