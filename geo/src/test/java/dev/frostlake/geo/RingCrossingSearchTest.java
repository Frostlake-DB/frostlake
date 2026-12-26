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

package dev.frostlake.geo;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The search for edges that cross looks only at edges whose boxes meet, and answers what comparing every pair answers:
 * the same two edges of a GEOGRAPHY ring, the same point of a GEOMETRY's. The rings lie anywhere, over the
 * antimeridian and round a pole too, with edges short and up to most of a half circle. The rings around a ring are
 * found the same way.
 */
public class RingCrossingSearchTest {

    private static final int RINGS = 6000;

    @Test
    public void aGeographyRingsFirstCrossing() {
        final Random random = new Random(20);
        int crossing = 0;
        for (int n = 0; n < RINGS; n++) {
            final double[][] ring = globeRing(random, n);
            final int[] expected = firstPair(ring);
            assertEquals(Arrays.toString(expected), Arrays.toString(SphereSpace.selfCrossing(ring)),
                "ring " + n + " " + Arrays.deepToString(ring));
            crossing += expected == null ? 0 : 1;
        }
        assertTrue(crossing > RINGS / 5 && crossing < RINGS * 4 / 5, "crossing rings: " + crossing);
    }

    @Test
    public void aGeometrysFirstMeeting() {
        final Random random = new Random(21);
        int meeting = 0;
        for (int n = 0; n < RINGS; n++) {
            final List<double[][]> rings = new ArrayList<double[][]>();
            rings.add(withoutRepeats(planeRing(random, n)));
            if (n % 3 == 0) {
                rings.add(withoutRepeats(planeRing(random, n + 1)));
            }
            final RingEdges edges = new RingEdges(rings);
            int size = 0;
            for (final double[][] ring : rings) {
                size += ring.length - 1;
            }
            final double[] expected = firstPoint(edges, size);
            assertEquals(Arrays.toString(expected), Arrays.toString(edges.firstMeeting()), "ring " + n);
            meeting += expected == null ? 0 : 1;
        }
        assertTrue(meeting > RINGS / 5 && meeting < RINGS * 4 / 5, "meeting rings: " + meeting);
    }

    private static int[] firstPair(final double[][] ring) {
        for (int i = 0; i + 1 < ring.length; i++) {
            for (int j = i + 2; j + 1 < ring.length; j++) {
                if (SphereSpace.edgesCross(new double[][] {ring[i], ring[i + 1]},
                        new double[][] {ring[j], ring[j + 1]})) {
                    return new int[] {i, j};
                }
            }
        }
        return null;
    }

    private static double[] firstPoint(final RingEdges edges, final int size) {
        for (int i = 0; i < size; i++) {
            for (int j = i + 1; j < size; j++) {
                final double[] met = edges.meeting(i, j);
                if (met != null) {
                    return met;
                }
            }
        }
        return null;
    }

    private static double[][] withoutRepeats(final double[][] ring) {
        final List<double[]> out = new ArrayList<double[]>();
        for (final double[] p : ring) {
            if (out.isEmpty() || !Arrays.equals(out.get(out.size() - 1), p)) {
                out.add(p);
            }
        }
        return out.toArray(new double[0][]);
    }

    /** Diamonds and squares laid into each other and beside each other: each lies in those it was laid into. */
    @Test
    public void theRingsAroundARing() {
        final Random random = new Random(22);
        for (int n = 0; n < 300; n++) {
            final List<double[][]> rings = new ArrayList<double[][]>();
            final List<List<Integer>> expected = new ArrayList<List<Integer>>();
            lay(random, rings, expected, new ArrayList<Integer>(), false, 0, 0, 1 << 20);
            final RingEdges edges = new RingEdges(rings);
            for (int ring = 0; ring < rings.size(); ring++) {
                assertEquals(expected.get(ring), edges.around(ring), "ring " + ring + " of " + n);
            }
        }
    }

    private static void lay(final Random random, final List<double[][]> rings, final List<List<Integer>> expected,
                            final List<Integer> around, final boolean diamond, final double x, final double y,
                            final double reach) {
        final int ring = rings.size();
        final double[][] corners = diamond
            ? new double[][] {{x - reach, y}, {x, y + reach}, {x + reach, y}, {x, y - reach}, {x - reach, y}}
            : new double[][] {{x - reach, y - reach}, {x - reach, y + reach}, {x + reach, y + reach},
                {x + reach, y - reach}, {x - reach, y - reach}};
        rings.add(corners);
        expected.add(around);
        final List<Integer> inside = new ArrayList<Integer>(around);
        inside.add(ring);
        if (reach < 1 << 14) {
            return;
        }
        // Four places in the half square that both shapes hold; diamonds in a square touch it and each other at times.
        for (int place = 0; place < 4; place++) {
            if (random.nextInt(3) > 0) {
                final double quarter = reach / 2;
                final boolean next = random.nextBoolean();
                final double size = next && !diamond && random.nextBoolean() ? quarter : quarter / 4;
                final double off = diamond ? quarter / 2 : quarter;
                lay(random, rings, expected, inside, next, x + (place % 2 == 0 ? -off : off),
                    y + (place < 2 ? -off : off), size);
            }
        }
    }

    /**
     * A ring round a random centre, wavy, every third one with a few points moved; every tenth one of random points
     * all over the globe, and every tenth one on whole degrees, where edges touch and run over each other.
     */
    private static double[][] globeRing(final Random random, final int n) {
        final int size = 3 + random.nextInt(60);
        final double[][] ring = new double[size + 1][];
        if (n % 10 == 1) {
            for (int i = 0; i < size; i++) {
                ring[i] = new double[] {random.nextDouble() * 360 - 180, random.nextDouble() * 180 - 90};
            }
        } else if (n % 10 == 2) {
            final int west = new int[] {-180, 0, 176}[random.nextInt(3)];
            for (int i = 0; i < size; i++) {
                ring[i] = new double[] {west + random.nextInt(5), random.nextInt(5) * (random.nextBoolean() ? 1 : 0)};
            }
        } else {
            // Centres on a pole, by one, on the antimeridian, by it, and anywhere.
            final double latitude = new double[] {90, -90, 88, 10, random.nextDouble() * 170 - 85}[n % 5];
            final double longitude = n % 5 < 3 ? 0 : n % 5 == 3 ? 180 - random.nextInt(2) : random.nextDouble() * 360;
            final double radius = Math.pow(10, random.nextDouble() * 4 - 2.05);
            final double wave = random.nextDouble() * 0.6;
            final int waves = 1 + random.nextInt(9);
            for (int i = 0; i < size; i++) {
                final double turn = 2 * Math.PI * i / size;
                ring[i] = around(longitude, latitude, turn, radius * (1 + wave * Math.sin(waves * turn)));
            }
            moveSome(random, n, ring, size);
        }
        ring[size] = ring[0];
        return ring;
    }

    private static double[][] planeRing(final Random random, final int n) {
        final int size = 3 + random.nextInt(60);
        final double[][] ring = new double[size + 1][];
        final double x = random.nextInt(3) * 40;
        final double wave = random.nextDouble() * 0.6;
        for (int i = 0; i < size; i++) {
            final double turn = 2 * Math.PI * i / size;
            final double radius = 10 * (1 + wave * Math.sin(5 * turn));
            ring[i] = n % 5 == 2 ? new double[] {random.nextInt(6), random.nextInt(6)}
                : new double[] {x + radius * Math.cos(turn), radius * Math.sin(turn)};
        }
        moveSome(random, n, ring, size);
        ring[size] = ring[0];
        return ring;
    }

    private static void moveSome(final Random random, final int n, final double[][] ring, final int size) {
        if (n % 3 == 0) {
            for (int moved = 1 + random.nextInt(3); moved > 0; moved--) {
                ring[random.nextInt(size)] = ring[random.nextInt(size)].clone();
            }
        }
    }

    /** The point a distance in degrees from a centre, in a direction. */
    private static double[] around(final double longitude, final double latitude, final double turn,
                                   final double distance) {
        final double from = Math.toRadians(latitude);
        final double far = Math.toRadians(distance);
        final double to = Math.asin(Math.max(-1, Math.min(1,
            Math.sin(from) * Math.cos(far) + Math.cos(from) * Math.sin(far) * Math.cos(turn))));
        final double east = Math.atan2(Math.sin(turn) * Math.sin(far) * Math.cos(from),
            Math.cos(far) - Math.sin(from) * Math.sin(to));
        double degrees = (longitude + Math.toDegrees(east)) % 360;
        degrees = degrees > 180 ? degrees - 360 : degrees < -180 ? degrees + 360 : degrees;
        return new double[] {degrees, Math.toDegrees(to)};
    }
}
