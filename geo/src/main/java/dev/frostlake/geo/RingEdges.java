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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The edges of a GEOMETRY's rings in the plane, in their order, every ring running with its polygon's inside on the
 * right: where two of them meet in a way no valid polygon has, and which rings lie around a ring. Both look only at the
 * edges whose box is met.
 */
final class RingEdges {

    /** Per ring its points, the first repeated at the end, no two in a row the same. */
    private final List<double[][]> rings;
    /** Per ring the place of its first edge, and the number of all edges at the end. */
    private final int[] starts;
    private final double[][][] edges;
    private final int[] ringOf;
    private final double[][] boxes;
    private final EdgeBoxes near;
    /** Per axis the least values of the rings, ascending, and the greatest ones. */
    private final double[][] lows;
    private final double[][] highs;

    /**
     * @param rings the rings, each its points with the first repeated at the end, no two in a row the same and the
     *              polygon's inside on the right of its edges
     */
    RingEdges(final List<double[][]> rings) {
        this.rings = rings;
        starts = new int[rings.size() + 1];
        for (int r = 0; r < rings.size(); r++) {
            starts[r + 1] = starts[r] + rings.get(r).length - 1;
        }
        final int size = starts[rings.size()];
        edges = new double[size][][];
        ringOf = new int[size];
        boxes = new double[size][];
        lows = new double[2][rings.size()];
        highs = new double[2][rings.size()];
        for (int axis = 0; axis < 2; axis++) {
            Arrays.fill(lows[axis], Double.POSITIVE_INFINITY);
            Arrays.fill(highs[axis], Double.NEGATIVE_INFINITY);
        }
        for (int r = 0; r < rings.size(); r++) {
            final double[][] ring = rings.get(r);
            for (int i = 0; i + 1 < ring.length; i++) {
                final int at = starts[r] + i;
                edges[at] = new double[][] {ring[i], ring[i + 1]};
                ringOf[at] = r;
                boxes[at] = new double[] {Math.min(ring[i][0], ring[i + 1][0]), Math.min(ring[i][1], ring[i + 1][1]),
                    Math.max(ring[i][0], ring[i + 1][0]), Math.max(ring[i][1], ring[i + 1][1])};
                for (int axis = 0; axis < 2; axis++) {
                    lows[axis][r] = Math.min(lows[axis][r], boxes[at][axis]);
                    highs[axis][r] = Math.max(highs[axis][r], boxes[at][axis + 2]);
                }
            }
        }
        for (int axis = 0; axis < 2; axis++) {
            Arrays.sort(lows[axis]);
            Arrays.sort(highs[axis]);
        }
        near = new EdgeBoxes(boxes, 2);
    }

    /** Where the first edge that meets a later one in a way no valid polygon has does so; null where none does. */
    double[] firstMeeting() {
        for (int i = 0; i < edges.length; i++) {
            for (int j = near.next(boxes[i], i + 1); j >= 0; j = near.next(boxes[i], j + 1)) {
                final double[] met = meeting(i, j);
                if (met != null) {
                    return met;
                }
            }
        }
        return null;
    }

    /**
     * Where two edges cross, start to run along each other, or touch in a point where their rings cross or one ring
     * pinches its polygon's inside off; null for edges that are apart or touch in another way.
     */
    double[] meeting(final int one, final int other) {
        final double[][] e = edges[one];
        final double[][] f = edges[other];
        final int fromFirst = side(e[0], e[1], f[0]);
        final int fromSecond = side(e[0], e[1], f[1]);
        if (fromFirst * fromSecond > 0) {
            return null;
        }
        if (fromFirst == 0 && fromSecond == 0) {
            final double low = Math.min(position(e, f[0]), position(e, f[1]));
            final double high = Math.max(position(e, f[0]), position(e, f[1]));
            if (Math.min(position(e, e[1]), high) > Math.max(0, low)) {
                return low <= 0 ? e[0] : position(e, f[0]) == low ? f[0] : f[1];
            }
            return same(e[1], f[1]) ? touching(one, other, e[1]) : null;
        }
        final int first = side(f[0], f[1], e[0]);
        final int second = side(f[0], f[1], e[1]);
        if (first * second > 0) {
            return null;
        }
        if (fromFirst * fromSecond < 0 && first * second < 0) {
            final double ex = e[1][0] - e[0][0];
            final double ey = e[1][1] - e[0][1];
            final double fx = f[1][0] - f[0][0];
            final double fy = f[1][1] - f[0][1];
            final double at = ((f[0][0] - e[0][0]) * fy - (f[0][1] - e[0][1]) * fx) / (ex * fy - ey * fx);
            return new double[] {e[0][0] + at * ex, e[0][1] + at * ey};
        }
        // They touch. A point where an edge starts is looked at with the edge before it, which ends there.
        if (fromFirst == 0 || first == 0) {
            return null;
        }
        return touching(one, other, second == 0 ? e[1] : f[1]);
    }

    /** The point the two edges touch in, neither of them starting there, where it is one no valid polygon has. */
    private double[] touching(final int one, final int other, final double[] point) {
        final double[] before = edges[one][0];
        final double[] after = after(one, point);
        final int in = sideOfTurn(before, point, after, edges[other][0]);
        final int out = sideOfTurn(before, point, after, after(other, point));
        if (in == 0 || out == 0) {
            return null;
        }
        return in != out || in < 0 && ringOf[one] == ringOf[other] ? point : null;
    }

    /** The point the ring goes on to from a point of the edge other than its start. */
    private double[] after(final int edge, final double[] point) {
        if (!same(edges[edge][1], point)) {
            return edges[edge][1];
        }
        final int ring = ringOf[edge];
        return edges[edge + 1 < starts[ring + 1] ? edge + 1 : starts[ring]][1];
    }

    /** On which side of the way from {@code a} over {@code turn} to {@code b} the point falls, 0 on it. */
    private static int sideOfTurn(final double[] a, final double[] turn, final double[] b, final double[] p) {
        final int first = side(a, turn, p);
        final int second = side(turn, b, p);
        if (first == 0 && ahead(turn, a, p) || second == 0 && ahead(turn, b, p)) {
            return 0;
        }
        final int turned = side(a, turn, b);
        if (turned == 0) {
            return first;
        }
        return first == turned && second == turned ? turned : -turned;
    }

    private static boolean ahead(final double[] from, final double[] to, final double[] p) {
        return (to[0] - from[0]) * (p[0] - from[0]) + (to[1] - from[1]) * (p[1] - from[1]) > 0;
    }

    /**
     * The rings another ring lies in. No two rings cross or run along each other, so any point of the ring that is not
     * on another one tells.
     *
     * @param ring the ring's place
     * @return the places of the rings around it
     */
    List<Integer> around(final int ring) {
        final double[][] points = rings.get(ring);
        for (int i = 0; i + 1 < points.length; i++) {
            final List<Integer> found = around(ring, points[i]);
            if (found != null) {
                return found;
            }
        }
        for (int i = 0; i + 1 < points.length; i++) {
            final List<Integer> found = around(ring, new double[] {(points[i][0] + points[i + 1][0]) / 2,
                (points[i][1] + points[i + 1][1]) / 2});
            if (found != null) {
                return found;
            }
        }
        return new ArrayList<Integer>();
    }

    /**
     * The other rings a point lies in, those a ray from it leaves once more than it enters; null where it lies on one.
     */
    private List<Integer> around(final int ring, final double[] point) {
        // The way out that has the fewer rings on it, so that rings standing in a row are not all passed.
        final int along = ringsAt(1, point[1]) <= ringsAt(0, point[0]) ? 0 : 1;
        final int across = 1 - along;
        final double[] ray = {point[0], point[1], point[0], point[1]};
        ray[along + 2] = Double.POSITIVE_INFINITY;
        final List<Integer> found = new ArrayList<Integer>();
        int current = -1;
        boolean inside = false;
        // The edges come ring by ring.
        for (int j = near.next(ray, 0); j >= 0; j = near.next(ray, j + 1)) {
            if (ringOf[j] == ring) {
                continue;
            }
            if (ringOf[j] != current) {
                if (inside) {
                    found.add(current);
                }
                current = ringOf[j];
                inside = false;
            }
            final double[][] edge = edges[j];
            final int place = side(edge[0], edge[1], point);
            if (place == 0 && point[along] >= boxes[j][along]) {
                return null;
            }
            final boolean rises = edge[1][across] > point[across];
            if (rises != edge[0][across] > point[across] && place == (rises == (along == 0) ? 1 : -1)) {
                inside = !inside;
            }
        }
        if (inside) {
            found.add(current);
        }
        return found;
    }

    /** How many rings reach over a value on an axis, about. */
    private int ringsAt(final int axis, final double value) {
        final int begun = Arrays.binarySearch(lows[axis], value);
        final int ended = Arrays.binarySearch(highs[axis], value);
        return (begun < 0 ? -1 - begun : begun) - (ended < 0 ? -1 - ended : ended);
    }

    /** How far along the edge the point's projection falls, in the edge's own direction. */
    private static double position(final double[][] e, final double[] p) {
        return (p[0] - e[0][0]) * (e[1][0] - e[0][0]) + (p[1] - e[0][1]) * (e[1][1] - e[0][1]);
    }

    /** On which side of the line from {@code a} to {@code b} the point falls: 1 left, -1 right, 0 on it. */
    static int side(final double[] a, final double[] b, final double[] p) {
        final double left = (b[0] - a[0]) * (p[1] - a[1]);
        final double right = (b[1] - a[1]) * (p[0] - a[0]);
        if (Math.abs(left - right) > 1e-14 * (Math.abs(left) + Math.abs(right))) {
            return left > right ? 1 : -1;
        }
        final BigDecimal ax = new BigDecimal(a[0]);
        final BigDecimal ay = new BigDecimal(a[1]);
        return new BigDecimal(b[0]).subtract(ax).multiply(new BigDecimal(p[1]).subtract(ay))
            .compareTo(new BigDecimal(b[1]).subtract(ay).multiply(new BigDecimal(p[0]).subtract(ax)));
    }

    static boolean same(final double[] p, final double[] q) {
        return p[0] == q[0] && p[1] == q[1];
    }
}
