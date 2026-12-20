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

package dev.frostlake.types;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@link DecimalText#spelled} answers exactly where {@link DecimalText#parse} does, with the same number. */
public class DecimalTextSpelledTest {

    private static final String[] TEXTS = {
        "", "0", "-0", "+0", "1", "-1", "+1", "12.5", ".5", "5.", "-.5", "+5.", ".", "-", "+", "-.", "1e5", "1E5",
        "1e+5", "1e-5", "1.5e-39", ".5e3", "5.e3", "e5", "1e", "1e+", "1e-", "1e5.5", "1.2.3", "--1", "+-1", " 1",
        "1 ", "1_000", "0x10", "NaN", "Infinity", "-Infinity", "1d", "1f", "abc", "1e2147483648", "1e-2147483649",
        "1e2147483647", "\u0661", "\uff11", "12345678901234567890123456789012345678901234567890", "00012", "-0.000"};

    private static void agrees(final String text) {
        BigDecimal parsed;
        try {
            parsed = DecimalText.parse(text);
        } catch (final NumberFormatException refused) {
            parsed = null;
        }
        final BigDecimal spelled = DecimalText.spelled(text);
        if (parsed == null) {
            assertNull(spelled, text);
        } else {
            assertEquals(parsed, spelled, text);
            assertEquals(parsed.scale(), spelled.scale(), text);
        }
    }

    @Test
    public void theSameAsParseForEachTextOfNote() {
        for (final String text : TEXTS) {
            agrees(text);
        }
    }

    @Test
    public void theSameAsParseForTextsMadeAtRandom() {
        final String alphabet = "0123456789+-.eE x\u0661";
        final Random random = new Random(20261220L);
        for (int i = 0; i < 200_000; i++) {
            final StringBuilder text = new StringBuilder();
            final int length = random.nextInt(9);
            for (int j = 0; j < length; j++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            agrees(text.toString());
        }
    }
}
