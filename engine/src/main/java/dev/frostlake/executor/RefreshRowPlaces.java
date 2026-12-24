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
 * Where the rows of one content lay among the rows a dynamic table held, in order, and how many of them the rows a
 * refresh read have taken so far: each row read takes the first place left.
 */
final class RefreshRowPlaces {

    private int[] places = new int[1];
    private int count;
    private int taken;

    RefreshRowPlaces(final int first) {
        places[0] = first;
        count = 1;
    }

    /** One more row of this content, lying after the ones noted. */
    void add(final int place) {
        if (count == places.length) {
            places = Arrays.copyOf(places, count * 2);
        }
        places[count++] = place;
    }

    /**
     * Takes the first place no row read has taken.
     *
     * @return the place, or -1 when every row of this content is taken
     */
    int take() {
        return taken < count ? places[taken++] : -1;
    }
}
