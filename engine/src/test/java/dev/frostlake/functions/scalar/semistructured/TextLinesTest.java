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
package dev.frostlake.functions.scalar.semistructured;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The lines of a text are counted on from the offset asked for last, so asking for the line of each record of a
 * file in turn looks at each character once; an earlier offset is answered as rightly, from the start again.
 */
public class TextLinesTest {

    @Test
    public void anOffsetStandsOnTheLineItsLineFeedsBeforeItMake() {
        final TextLines lines = new TextLines("ab\ncd\n\nef");
        assertEquals(1, lines.lineOf(0));
        assertEquals(1, lines.lineOf(2), "a line feed belongs to the line it ends");
        assertEquals(2, lines.lineOf(3));
        assertEquals(2, lines.lineOf(5));
        assertEquals(3, lines.lineOf(6));
        assertEquals(4, lines.lineOf(7));
        assertEquals(4, lines.lineOf(9));
    }

    @Test
    public void anOffsetOutsideTheTextStandsOnItsFirstOrLastLine() {
        final TextLines lines = new TextLines("a\nb\n");
        assertEquals(3, lines.lineOf(4));
        assertEquals(3, lines.lineOf(400));
        assertEquals(1, lines.lineOf(-1));
        assertEquals(1, new TextLines("").lineOf(0));
        assertEquals(1, new TextLines("").lineOf(7));
    }

    @Test
    public void risingOffsetsLookAtEachCharacterOnce() {
        final StringBuilder text = new StringBuilder();
        final int records = 5000;
        for (int i = 0; i < records; i++) {
            text.append("{\"a\":").append(i).append("}\n");
        }
        final TextLines lines = new TextLines(text.toString());
        int offset = 0;
        for (int i = 0; i < records; i++) {
            offset = text.indexOf("\n", offset) + 1;
            assertEquals(i + 2, lines.lineOf(offset));
        }
        assertEquals(text.length(), lines.examined(), "no character is looked at twice");
        assertEquals(records + 1, lines.lineOf(offset), "the same offset again looks at nothing more");
        assertEquals(text.length(), lines.examined());
    }

    @Test
    public void anEarlierOffsetIsCountedFromTheStartAgain() {
        final TextLines lines = new TextLines("a\nb\nc\nd\n");
        assertEquals(4, lines.lineOf(6));
        assertEquals(6, lines.examined());
        assertEquals(2, lines.lineOf(2));
        assertEquals(8, lines.examined(), "the two characters before the earlier offset are looked at again");
        assertEquals(5, lines.lineOf(8), "and the count goes on from there");
        assertEquals(14, lines.examined());
    }
}
