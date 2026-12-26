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

package dev.frostlake.values;

import java.util.Comparator;

/**
 * How two texts order without a collation: by their code points, which is the order of their UTF-8 bytes. Java's own
 * {@link String#compareTo} orders by UTF-16 units and puts a character above U+FFFF, held as two surrogates, before the
 * characters from U+E000 to U+FFFF; everywhere else the two orders are one.
 */
public final class TextOrder {

    /** The order as a comparator. */
    public static final Comparator<String> BY_CODE_POINT = new Comparator<String>() {
        @Override
        public int compare(final String left, final String right) {
            return TextOrder.compare(left, right);
        }
    };

    /** The farthest two units can lie apart when one is a surrogate and the other a character above the surrogates. */
    private static final int WIDEST_SURROGATE_GAP = Character.MAX_VALUE - Character.MIN_SURROGATE;

    private TextOrder() {
    }

    /**
     * Orders two texts by their code points.
     *
     * @param left  one text
     * @param right the other
     * @return negative, zero or positive as the left text sorts before, with or after the right one
     */
    public static int compare(final String left, final String right) {
        final int byUnit = left.compareTo(right);
        if (byUnit == 0 || byUnit > WIDEST_SURROGATE_GAP || byUnit < -WIDEST_SURROGATE_GAP) {
            return byUnit;
        }
        final int shared = Math.min(left.length(), right.length());
        for (int i = 0; i < shared; i++) {
            final char l = left.charAt(i);
            final char r = right.charAt(i);
            if (l != r) {
                // A surrogate stands for a character above every one that a single unit holds.
                return l >= Character.MIN_SURROGATE && r >= Character.MIN_SURROGATE
                    && Character.isSurrogate(l) != Character.isSurrogate(r) ? (Character.isSurrogate(l) ? 1 : -1) : byUnit;
            }
        }
        return byUnit;
    }
}
