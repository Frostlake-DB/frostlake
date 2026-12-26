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

/**
 * The canonical texts made last for semi-structured values that hold their tree alone. A stored document keeps no
 * text beside its tree, or a table of them would hold each twice; what reads one value's text several times in a
 * row - a comparison, a function that asks twice - finds it here rather than making it each time.
 *
 * <p>A few hundred texts are remembered, each where its value's identity puts it, a later one taking the place of
 * an earlier: what is held is bounded by the count and by the longest text remembered, whatever the tables hold.
 * A place holds one whole {@link RecentVariantText} or another, so threads that read and write beside each other
 * need no lock.
 */
final class RecentVariantTexts {

    /** The longest text of the many places, and the longest remembered at all: a longer one stays with its value. */
    private static final int USUAL_LENGTH = 8 * 1024;
    private static final int LONGEST = 1024 * 1024;
    private static final int USUAL_PLACES = 256;
    private static final int LONG_PLACES = 8;

    private static final RecentVariantText[] RECENT = new RecentVariantText[USUAL_PLACES + LONG_PLACES];

    private RecentVariantTexts() {
    }

    /**
     * The text made last for a value.
     *
     * @param value the value
     * @return its text, or null when it is not remembered
     */
    static String of(final VariantValue value) {
        final int identity = System.identityHashCode(value);
        final RecentVariantText usual = RECENT[identity & (USUAL_PLACES - 1)];
        if (usual != null && usual.value() == value) {
            return usual.text();
        }
        final RecentVariantText large = RECENT[USUAL_PLACES + (identity & (LONG_PLACES - 1))];
        return large != null && large.value() == value ? large.text() : null;
    }

    /**
     * Remembers a value's text.
     *
     * @param value the value
     * @param text  its canonical text
     * @return whether it is remembered; a text too long to be is left to its value to keep
     */
    static boolean keep(final VariantValue value, final String text) {
        if (text.length() > LONGEST) {
            return false;
        }
        final int identity = System.identityHashCode(value);
        final int place = text.length() <= USUAL_LENGTH ? identity & (USUAL_PLACES - 1)
            : USUAL_PLACES + (identity & (LONG_PLACES - 1));
        RECENT[place] = new RecentVariantText(value, text);
        return true;
    }
}
