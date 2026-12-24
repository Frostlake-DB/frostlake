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

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JavaDoubleText#reads} is true for exactly the texts {@link Double#parseDouble(String)} reads: never false
 * for a text that method answers, which would lose a number, and never true for one it refuses, which would raise
 * the exception the question is asked to avoid.
 */
public class JavaDoubleTextTest {

    private static final String[] TEXTS = {"1", "-1", "+.5", ".5", "1e5", "NaN", "-Infinity", "+Infinity", "0x1p3", "1d",
        "1F", "0X1.8P1", "5.", "-0", "0x10", "0x1.8", "-0x10", "0x", "0xg", "1e", "1e+", "1e-5", "1E+05", "..", ".", "",
        "+", "-", "inf", "-inf", "nan", "1_000", "1,000", " 42 ", "\t42", "42\n", "1e400", "1e-400", "1e99999999999",
        "1e-99999999999", "123456789012345678901234567890123456789", "\u0664\u0668", "\uff11\uff12", "0x1p", "0x1p+",
        "0x.p1", "0x1.p1", "0x.8p1", "0x1p1f", "0x1p1.5", "0x1.2.3p1", "1f", "1dd", "1ef", "abc", "12ab", "007",
        "3f2a9c1e-7b4d-4e8a-9f3c-2d1e5a6b7c8d", "1.2.3", "--1", "+-1", "1-", "e5", "E", "1 2", "NAN", "INFINITY",
        "Infinity1", "NaNa", "Na", "Infinit", "0.", "0.0e0", "00x1p1", "0x1P-1D", "+0X.Ap2", "1e5d", "1e5 ", " 1e5",
        "0e", "0.e1", ".e1", "1.e1", "1.f", ".d", "+NaN", "-NaN", "NaNf", "Infinityd", "0X", "0x.", "0xp1", "0x1.8",
        "\u00a01", "1\u00a0", "\u00001\u0000", "1e1e1", "1e+-1", "0x1p1p1", "1x", "0b1"};

    private static final String ALPHABET = "01234567890123456789+-..eExXpPNaInfitydDfF abc";

    private static boolean parses(final String text) {
        try {
            Double.parseDouble(text);
            return true;
        } catch (final NumberFormatException refused) {
            return false;
        }
    }

    @Test
    public void aNumberInAnyOfItsWritingsIsReadAndAnIdentifierIsNot() {
        assertTrue(JavaDoubleText.reads("42"));
        assertTrue(JavaDoubleText.reads(" -4.2e-1 "));
        assertTrue(JavaDoubleText.reads("0x1.8p1"));
        assertTrue(JavaDoubleText.reads("7d"), "a type suffix ends a number");
        assertFalse(JavaDoubleText.reads("3f2a9c1e-7b4d-4e8a-9f3c-2d1e5a6b7c8d"));
        assertFalse(JavaDoubleText.reads("0x10"), "a hexadecimal number needs its exponent");
        assertFalse(JavaDoubleText.reads("1.2.3"));
        assertFalse(JavaDoubleText.reads(""));
    }

    @Test
    public void everyTextIsReadWhenParseDoubleReadsItAndOnlyThen() {
        for (final String text : TEXTS) {
            assertEquals(parses(text), JavaDoubleText.reads(text), text);
        }
    }

    @Test
    public void textsOfANumbersCharactersAreReadWhenParseDoubleReadsThemAndOnlyThen() {
        final Random random = new Random(20261224L);
        for (int i = 0; i < 300_000; i++) {
            final StringBuilder text = new StringBuilder();
            final int length = random.nextInt(i % 4 == 0 ? 24 : 9);
            for (int j = 0; j < length; j++) {
                text.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
            }
            assertEquals(parses(text.toString()), JavaDoubleText.reads(text.toString()), text.toString());
        }
    }

    @Test
    public void textsOneChangeAwayFromANumberAreReadWhenParseDoubleReadsThemAndOnlyThen() {
        final Random random = new Random(20261225L);
        for (int i = 0; i < 200_000; i++) {
            final StringBuilder text = new StringBuilder(TEXTS[random.nextInt(TEXTS.length)]);
            final int at = text.length() == 0 ? 0 : random.nextInt(text.length() + 1);
            final char c = ALPHABET.charAt(random.nextInt(ALPHABET.length()));
            final int kind = random.nextInt(3);
            if (kind == 0 && at < text.length()) {
                text.deleteCharAt(at);
            } else if (kind == 1) {
                text.insert(at, c);
            } else if (at < text.length()) {
                text.setCharAt(at, c);
            }
            assertEquals(parses(text.toString()), JavaDoubleText.reads(text.toString()), text.toString());
        }
    }
}
