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

import java.util.Arrays;

/**
 * The places of a table's rows in one point of its history, kept as runs. A place is a stored row's as
 * {@code -(place + 1)} or a past row's index, and a table's rows mostly follow each other from one point to the next,
 * so that a point of a large table is a few runs rather than a number for each row. A run is the place it begins at and
 * how many rows it holds: from a negative place on each row's is one less, from any other one more.
 */
final class PlaceRuns {

    private PlaceRuns() {
    }

    /**
     * The runs of places.
     *
     * @param places the places
     * @param count  how many of them there are
     * @return the runs, a place and a count each
     */
    static int[] of(final int[] places, final int count) {
        int[] runs = new int[16];
        int used = 0;
        for (int i = 0; i < count; i++) {
            final int length = used == 0 ? 0 : runs[used - 1];
            if (used > 0 && places[i] == at(runs[used - 2], length)
                    && places[i] < 0 == runs[used - 2] < 0) {
                runs[used - 1] = length + 1;
                continue;
            }
            if (used == runs.length) {
                runs = Arrays.copyOf(runs, used * 2);
            }
            runs[used] = places[i];
            runs[used + 1] = 1;
            used += 2;
        }
        return Arrays.copyOf(runs, used);
    }

    /**
     * The places runs hold.
     *
     * @param runs the runs
     * @return each row's place
     */
    static int[] places(final int[] runs) {
        int count = 0;
        for (int r = 1; r < runs.length; r += 2) {
            count += runs[r];
        }
        final int[] places = new int[count];
        int next = 0;
        for (int r = 0; r < runs.length; r += 2) {
            for (int i = 0; i < runs[r + 1]; i++) {
                places[next++] = at(runs[r], i);
            }
        }
        return places;
    }

    /** The place a number of rows into the run that begins at one. */
    private static int at(final int first, final int into) {
        return first < 0 ? first - into : first + into;
    }
}
