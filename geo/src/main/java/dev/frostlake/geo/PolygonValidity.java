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

import dev.frostlake.values.GeoValue;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Refuses a polygon that is not valid (live-verified), whichever way its rings run. A GEOMETRY's rings are first
 * looked at one by one, for a spike - an edge that runs back over the one before it - and for enclosing no area, as a
 * bow tie of two equal halves does, which reads as a wrong orientation; then the edges of all of them, for two that
 * cross or run along each other and for a ring that touches itself where its polygon falls apart; then the holes, for
 * one outside its outer ring and for one inside another; last the polygons, for one inside another. Polygons that
 * touch in a point are valid, and so is a hole that touches its outer ring in one. A GEOGRAPHY's polygon is refused
 * where two edges of a ring cross, or two of different rings.
 */
final class PolygonValidity {

    private static final String GEOMETRY = "Geometry validation failed: ";
    private static final String GEOGRAPHY = "Geography validation failed: ";

    private PolygonValidity() {
    }

    /** Refuses the value where one of its polygons is not valid. */
    static void check(final GeoValue value) {
        check(value.node(), value.isGeography());
    }

    /** Checks one shape; a collection's members each on their own, since they may lie over each other. */
    private static void check(final JsonNode shape, final boolean geography) {
        if ("GeometryCollection".equals(shape.get("type").asText())) {
            for (final JsonNode member : shape.get("geometries")) {
                check(member, geography);
            }
            return;
        }
        final List<double[][][]> polygons = new GeoParts(shape).polygons();
        if (polygons.isEmpty()) {
            return;
        }
        if (geography) {
            for (final double[][][] rings : polygons) {
                checkLoops(rings);
            }
            return;
        }
        final List<double[][]> rings = new ArrayList<double[][]>();
        final List<Integer> polygonOf = new ArrayList<Integer>();
        for (int polygon = 0; polygon < polygons.size(); polygon++) {
            for (int r = 0; r < polygons.get(polygon).length; r++) {
                rings.add(checkedRing(polygons.get(polygon)[r], r > 0));
                polygonOf.add(polygon);
            }
        }
        final RingEdges edges = new RingEdges(rings);
        final double[] point = edges.firstMeeting();
        if (point != null) {
            throw new RuntimeException(GEOMETRY
                + "Geometry has invalid self-intersections. A self-intersection point was found at "
                + pointText(point));
        }
        checkHoles(edges, polygonOf);
        checkPolygonsApart(edges, polygonOf);
    }

    private static void checkLoops(final double[][][] rings) {
        for (final double[][] ring : rings) {
            final int[] crossing = SphereSpace.selfCrossing(ring);
            if (crossing != null) {
                throw new RuntimeException(GEOGRAPHY + "Edge " + edgeText(ring, crossing[0]) + " crosses edge "
                    + edgeText(ring, crossing[1]));
            }
        }
        final int[] crossing = rings.length > 1 ? SphereSpace.ringsCrossing(rings) : null;
        if (crossing != null) {
            throw new RuntimeException(GEOGRAPHY + "Loop " + crossing[0] + " edge "
                + edgeText(rings[crossing[0]], crossing[1]) + " crosses loop " + crossing[2] + " edge "
                + edgeText(rings[crossing[2]], crossing[3]));
        }
    }

    private static String edgeText(final double[][] ring, final int at) {
        return String.format(Locale.ROOT, "(%.6f,%.6f) -- (%.6f,%.6f)", ring[at][0], ring[at][1], ring[at + 1][0],
            ring[at + 1][1]);
    }

    /**
     * A ring's points, the first repeated at the end, without one that repeats the point before it: an outer ring's
     * clockwise, a hole's the other way. A ring that has a spike or encloses no area is refused.
     */
    private static double[][] checkedRing(final double[][] closed, final boolean hole) {
        final List<double[]> ring = new ArrayList<double[]>();
        for (final double[] p : closed) {
            if (ring.isEmpty() || !RingEdges.same(ring.get(ring.size() - 1), p)) {
                ring.add(p);
            }
        }
        if (ring.size() == 1 || !RingEdges.same(ring.get(0), ring.get(ring.size() - 1))) {
            ring.add(ring.get(0));
        }
        final int size = ring.size() - 1;
        BigDecimal area = BigDecimal.ZERO;
        for (int i = 0; i < size; i++) {
            final double[] p = ring.get(i);
            final double[] q = ring.get(i + 1);
            area = area.add(product(p[0], q[1])).subtract(product(q[0], p[1]));
        }
        final boolean turned = area.signum() == (hole ? -1 : 1);
        final double[][] out = new double[size + 1][];
        for (int i = 0; i <= size; i++) {
            out[i] = ring.get(turned ? size - i : i);
        }
        for (int i = 0; i < size && size > 2; i++) {
            final double[] apex = out[i + 1];
            if (isSpike(out[i], apex, out[i + 2 > size ? 1 : i + 2])) {
                throw new RuntimeException(GEOMETRY + "Geometry has spikes. A spike point was found with apex at "
                    + pointText(apex));
            }
        }
        if (area.signum() == 0) {
            throw new RuntimeException(GEOMETRY + "Geometry has wrong orientation");
        }
        return out;
    }

    private static boolean isSpike(final double[] p, final double[] apex, final double[] q) {
        return RingEdges.side(p, apex, q) == 0
            && (apex[0] - p[0]) * (q[0] - apex[0]) + (apex[1] - p[1]) * (q[1] - apex[1]) < 0;
    }

    /**
     * Refuses a polygon with a hole outside its outer ring, or with one inside another.
     *
     * @param edges     the edges of all rings
     * @param polygonOf per ring its polygon; a polygon's first ring is its outer one
     */
    private static void checkHoles(final RingEdges edges, final List<Integer> polygonOf) {
        int outer = 0;
        boolean nested = false;
        for (int ring = 0; ring < polygonOf.size(); ring++) {
            if (isOuter(polygonOf, ring)) {
                refuseNested(nested);
                outer = ring;
                nested = false;
                continue;
            }
            boolean held = false;
            for (final int around : edges.around(ring)) {
                held |= around == outer;
                nested |= around != outer && polygonOf.get(around).equals(polygonOf.get(ring));
            }
            if (!held) {
                throw new RuntimeException(GEOMETRY + "Geometry has interior rings defined outside the outer boundary");
            }
        }
        refuseNested(nested);
    }

    private static void refuseNested(final boolean nested) {
        if (nested) {
            throw new RuntimeException(GEOMETRY + "Geometry has nested interior rings");
        }
    }

    /** Refuses a polygon that lies in another one and in none of its holes. */
    private static void checkPolygonsApart(final RingEdges edges, final List<Integer> polygonOf) {
        if (polygonOf.get(polygonOf.size() - 1) == 0) {
            return;
        }
        for (int ring = 0; ring < polygonOf.size(); ring++) {
            if (!isOuter(polygonOf, ring)) {
                continue;
            }
            final Set<Integer> around = new HashSet<Integer>();
            for (final int other : edges.around(ring)) {
                // A polygon's outer ring comes before its holes.
                if (isOuter(polygonOf, other)) {
                    around.add(polygonOf.get(other));
                } else {
                    around.remove(polygonOf.get(other));
                }
            }
            if (!around.isEmpty()) {
                throw new RuntimeException(GEOMETRY + "Multi-polygon has intersecting interiors");
            }
        }
    }

    private static boolean isOuter(final List<Integer> polygonOf, final int ring) {
        return ring == 0 || !polygonOf.get(ring).equals(polygonOf.get(ring - 1));
    }

    private static BigDecimal product(final double a, final double b) {
        return new BigDecimal(a).multiply(new BigDecimal(b));
    }

    private static String pointText(final double[] p) {
        return "(" + GeoNumbers.quoted(p[0]) + ", " + GeoNumbers.quoted(p[1]) + ")";
    }
}
