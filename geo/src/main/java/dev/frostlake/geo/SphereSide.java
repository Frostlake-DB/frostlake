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

/**
 * On which side of a great circle a point of the sphere falls, never undecided: the sign of the exact determinant of
 * the three unit vectors as doubles hold them, and where that is zero the sign the determinant takes once every
 * coordinate is moved by a different infinitely small amount (the symbolic perturbation of the S2 library's
 * {@code Sign}). So a point on a polygon's edge belongs to the polygon on one side of the edge and not to the one on
 * the other, always the same way.
 */
final class SphereSide {

    /** How far the determinant of three unit vectors computed in doubles is from the exact one at most. */
    private static final double DETERMINANT_ERROR = 3.6548 * Math.ulp(1.0);

    private SphereSide() {
    }

    /**
     * The orientation of three points: 1 where they turn counter-clockwise, -1 clockwise, 0 only where two of them
     * are the same point.
     */
    static int of(final double[] a, final double[] b, final double[] c) {
        final double computed = (a[1] * b[2] - a[2] * b[1]) * c[0] + (a[2] * b[0] - a[0] * b[2]) * c[1]
            + (a[0] * b[1] - a[1] * b[0]) * c[2];
        if (Math.abs(computed) > DETERMINANT_ERROR) {
            return computed > 0 ? 1 : -1;
        }
        if (compare(a, b) == 0 || compare(b, c) == 0 || compare(c, a) == 0) {
            return 0;
        }
        // The points in ascending order, so that every order of the same three agrees.
        double[] x = a;
        double[] y = b;
        double[] z = c;
        int turned = 1;
        if (compare(x, y) > 0) {
            final double[] held = x;
            x = y;
            y = held;
            turned = -turned;
        }
        if (compare(y, z) > 0) {
            final double[] held = y;
            y = z;
            z = held;
            turned = -turned;
        }
        if (compare(x, y) > 0) {
            final double[] held = x;
            x = y;
            y = held;
            turned = -turned;
        }
        final BigDecimal[] u = exact(x);
        final BigDecimal[] v = exact(y);
        final BigDecimal[] w = exact(z);
        final BigDecimal[] normal = {minor(v, w, 1, 2), minor(v, w, 2, 0), minor(v, w, 0, 1)};
        final int sign = u[0].multiply(normal[0]).add(u[1].multiply(normal[1])).add(u[2].multiply(normal[2])).signum();
        return turned * (sign != 0 ? sign : perturbed(u, v, w, normal));
    }

    /**
     * Whether the arcs {@code a}–{@code b} and {@code c}–{@code d} cross; arcs that share an end point do not.
     */
    static boolean cross(final double[] a, final double[] b, final double[] c, final double[] d) {
        final int turn = of(a, c, b);
        return turn != 0 && of(c, b, d) == turn && of(b, d, a) == turn && of(d, a, c) == turn;
    }

    /** The sign of the first coefficient that is not zero, the perturbations taken from the largest down. */
    private static int perturbed(final BigDecimal[] a, final BigDecimal[] b, final BigDecimal[] c,
                                 final BigDecimal[] normal) {
        final int[] signs = {
            normal[2].signum(),
            normal[1].signum(),
            normal[0].signum(),
            minor(c, a, 0, 1).signum(),
            c[0].signum(),
            -c[1].signum(),
            minor(c, a, 2, 0).signum(),
            c[2].signum(),
            minor(a, b, 0, 1).signum(),
            -b[0].signum(),
            b[1].signum(),
            a[0].signum()};
        for (final int sign : signs) {
            if (sign != 0) {
                return sign;
            }
        }
        return 1;
    }

    /** {@code p[i] * q[j] - p[j] * q[i]}. */
    private static BigDecimal minor(final BigDecimal[] p, final BigDecimal[] q, final int i, final int j) {
        return p[i].multiply(q[j]).subtract(p[j].multiply(q[i]));
    }

    private static BigDecimal[] exact(final double[] p) {
        return new BigDecimal[] {new BigDecimal(p[0]), new BigDecimal(p[1]), new BigDecimal(p[2])};
    }

    private static int compare(final double[] p, final double[] q) {
        for (int i = 0; i < 3; i++) {
            if (p[i] != q[i]) {
                return p[i] < q[i] ? -1 : 1;
            }
        }
        return 0;
    }
}
