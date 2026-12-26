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

/**
 * The lines of a text, counted on from the offset asked for last: a reader that asks for the line of each record
 * of a file as it reads on has every character looked at once, however many records the file holds. An offset
 * before the one asked for last is counted from the text's start again.
 */
final class TextLines {

    private final String text;
    /** The offset the line feeds are counted up to, and how many stand before it. */
    private int countedTo;
    private int feedsBefore;
    /** The characters looked at so far, by every question together. */
    private long examined;

    TextLines(final String text) {
        this.text = text;
    }

    /** The line an offset stands on, the first being 1; an offset past the text's end stands on its last line. */
    int lineOf(final int offset) {
        final int end = Math.max(0, Math.min(offset, text.length()));
        if (end < countedTo) {
            countedTo = 0;
            feedsBefore = 0;
        }
        for (int i = countedTo; i < end; i++) {
            if (text.charAt(i) == '\n') {
                feedsBefore++;
            }
        }
        examined += end - countedTo;
        countedTo = end;
        return feedsBefore + 1;
    }

    /** How many characters every question so far has looked at together. */
    long examined() {
        return examined;
    }
}
