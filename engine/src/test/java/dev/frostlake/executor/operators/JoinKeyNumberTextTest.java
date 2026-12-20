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

package dev.frostlake.executor.operators;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** A text a join key reads as a number is one {@link JoinOperator#mayParseAsDouble} lets through. */
public class JoinKeyNumberTextTest {

    private static void letThrough(final String text) {
        try {
            Double.parseDouble(text);
        } catch (final NumberFormatException refused) {
            return;
        }
        assertTrue(JoinOperator.mayParseAsDouble(text), text);
    }

    @Test
    public void everyTextThatParsesIsLetThrough() {
        final String[] texts = {"1", "-1", "+.5", ".5", "1e5", "NaN", "-Infinity", "+Infinity", "0x1p3", "1d", "1F",
            "0X1.8P1", "5.", "-0"};
        for (final String text : texts) {
            letThrough(text);
        }
        final String alphabet = "0123456789+-.eExXpPNaInfitydDfF ";
        final Random random = new Random(20261220L);
        for (int i = 0; i < 200_000; i++) {
            final StringBuilder text = new StringBuilder();
            final int length = random.nextInt(8);
            for (int j = 0; j < length; j++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            letThrough(text.toString().trim());
        }
    }
}
