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
package dev.frostlake.functions.scalar;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A JSON text written the strict way is told by one pass, and none of the rewritings of a lenient text changes it; a
 * text written otherwise is told apart, whatever its deviation.
 */
public class JsonStrictTextTest {

    private static final String[] PIECES = {"{", "}", "[", "]", ",", ":", " ", "\n", "\t", "\"a\"", "\"it's, [ ,]\"",
        "\"undefined\"", "\"\\\"\"", "\"\\\\u0000\"", "\"\\u0000\"", "true", "false", "null", "TRUE", "undefined", "nan", "inf",
        "0", "-1", "1.5", "1e5", "-2.5E-3", "01", "+1", ".5", "1.", ".", "- 1", "0x10", "a", "$", "'q'", "\u00a0", "\""};

    @Test
    public void aStrictTextIsLeftAsItIs() {
        final Random random = new Random(7);
        int strict = 0;
        for (int i = 0; i < 200_000; i++) {
            final StringBuilder text = new StringBuilder();
            final int pieces = 1 + random.nextInt(7);
            for (int p = 0; p < pieces; p++) {
                text.append(PIECES[random.nextInt(PIECES.length)]);
            }
            final String written = text.toString();
            if (JsonStrictText.read(written) != JsonStrictText.NOT_STRICT) {
                strict++;
                assertEquals(written, JsonTypeHelper.rewritten(written));
            }
        }
        assertTrue(strict > 1000, "strict texts among them: " + strict);
    }

    @Test
    public void aNumberTellsWhatItAsksFor() {
        assertEquals(JsonStrictText.PLAIN, JsonStrictText.read("{\"a\": [1, -0.5, \"1e5\"], \"b\": null}"));
        assertEquals(JsonStrictText.EXPONENT, JsonStrictText.read("[1, 2E+3]"));
        assertEquals(JsonStrictText.LONG_NUMBER, JsonStrictText.read("123456789012345678901234567890123456789"));
        assertEquals(JsonStrictText.EXPONENT | JsonStrictText.LONG_NUMBER,
            JsonStrictText.read("[1e1, 123456789012345678901234567890123456789]"));
    }

    @Test
    public void aDeviationIsToldApart() {
        final String[] lenient = {"[1,]", "[,1]", "[1,,2]", "{\"a\":1,}", "{a:1}", "{true:1}", "{'a':1}", "[TRUE]",
            "[undefined]", "NaN", "-inf", "01", "+1", "1.", ".5", "- 1", "0x1F", "1 a", "[\"\\u0000NaN\\u0000\"]",
            "\"open", "[1\u00a0]", "truest"};
        for (final String text : lenient) {
            assertEquals(JsonStrictText.NOT_STRICT, JsonStrictText.read(text), text);
        }
    }
}
