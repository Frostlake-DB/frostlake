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

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/** The places of a history point's rows survive being kept as runs, and following ones are one run. */
public class PlaceRunsTest {

    @Test
    public void followingPlacesAreOneRun() {
        assertArrayEquals(new int[0], PlaceRuns.of(new int[0], 0));
        assertArrayEquals(new int[] {-1, 4}, PlaceRuns.of(new int[] {-1, -2, -3, -4}, 4));
        assertArrayEquals(new int[] {0, 3}, PlaceRuns.of(new int[] {0, 1, 2}, 3));
        assertArrayEquals(new int[] {-1, 2, 7, 1, -4, 2}, PlaceRuns.of(new int[] {-1, -2, 7, -4, -5, 99}, 5));
        assertArrayEquals(new int[] {-1, 1, 0, 2, -1, 1}, PlaceRuns.of(new int[] {-1, 0, 1, -1}, 4));
    }

    @Test
    public void placesComeBackAsTheyWere() {
        final Random random = new Random(7);
        for (int round = 0; round < 200; round++) {
            final int[] places = new int[random.nextInt(300)];
            for (int i = 0; i < places.length; i++) {
                places[i] = i > 0 && random.nextInt(4) > 0 ? places[i - 1] + (places[i - 1] < 0 ? -1 : 1)
                    : random.nextInt(2000) - 1000;
            }
            assertArrayEquals(places, PlaceRuns.places(PlaceRuns.of(places, places.length)));
        }
    }
}
