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

package dev.frostlake.executor.expressions;

import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which texts a correlation key reads as the numbers they spell. */
public class SpelledNumberKeysTest {

    @Test
    public void plainDigitsSpellANumber() {
        assertEquals(new BigDecimal("1"), SpelledNumberKeys.numberOf("01"));
        assertEquals(new BigDecimal("-2.50"), SpelledNumberKeys.numberOf(" -2.50 "));
        assertEquals(new BigDecimal("4"), SpelledNumberKeys.numberOf("+4"));
    }

    @Test
    public void anyOtherTextIsLeftToTheComparison() {
        for (final String text : new String[] {"", " ", "x", "1x", "1e3", ".5", "5.", "-", "+", "--1", "1.2.3", "1,000",
                "0x10", "NaN", "1234567890123456789012345678901"}) {
            assertNull(SpelledNumberKeys.numberOf(text), text);
        }
    }

    @Test
    public void onlyTheMarkedKeysAreAskedAndRead() {
        final List<Row> rows = Arrays.asList(new Row(Arrays.<Object>asList("x", "1.0")),
            new Row(Arrays.<Object>asList("y", null)));
        assertTrue(SpelledNumberKeys.allSpelled(rows, new boolean[] {false, true}));
        assertFalse(SpelledNumberKeys.allSpelled(rows, new boolean[] {true, true}));
        final List<Row> read = SpelledNumberKeys.read(rows, new boolean[] {false, true});
        assertEquals(Arrays.<Object>asList("x", new BigDecimal("1.0")), read.get(0).getValues());
        assertEquals(Arrays.<Object>asList("y", null), read.get(1).getValues());
    }
}
