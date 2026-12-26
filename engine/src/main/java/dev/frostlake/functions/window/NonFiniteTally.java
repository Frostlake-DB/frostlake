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

package dev.frostlake.functions.window;

/**
 * The infinities and NaNs a moving frame holds, counted apart from its running sum of finite values. A running
 * sum cannot take an infinity back out — {@code inf - inf} is NaN — so a frame that has held one would answer NaN
 * for every frame after it; counting them instead lets the frame's sum be the finite running sum while it holds
 * none, and IEEE addition's answer over what it holds otherwise: NaN with a NaN or both infinities, else the
 * infinity.
 */
final class NonFiniteTally {

    private int positive;
    private int negative;
    private int notANumber;

    /**
     * Count a value entering the frame when it is not finite.
     *
     * @param value the entering value
     * @return true when the value was counted here, false when it is finite and goes to the running sum
     */
    boolean enter(final double value) {
        return tally(value, 1);
    }

    /**
     * Take a value leaving the frame out of the count when it is not finite.
     *
     * @param value the leaving value
     * @return true when the value was counted here, false when it is finite and leaves the running sum
     */
    boolean leave(final double value) {
        return tally(value, -1);
    }

    private boolean tally(final double value, final int step) {
        if (Double.isNaN(value)) {
            notANumber += step;
        } else if (value == Double.POSITIVE_INFINITY) {
            positive += step;
        } else if (value == Double.NEGATIVE_INFINITY) {
            negative += step;
        } else {
            return false;
        }
        return true;
    }

    /**
     * The frame's sum.
     *
     * @param finite the running sum of the frame's finite values
     * @return {@code finite} when the frame holds no infinity or NaN, else what adding them to it answers
     */
    double over(final double finite) {
        if (notANumber > 0) {
            return Double.NaN;
        }
        double sum = finite;
        if (positive > 0) {
            sum += Double.POSITIVE_INFINITY;
        }
        if (negative > 0) {
            sum += Double.NEGATIVE_INFINITY;
        }
        return sum;
    }
}
