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

package dev.frostlake.executor;

import org.antlr.v4.runtime.WritableToken;

import java.util.List;

/** Where the words of a statement read with edits stood in the text it was written in. */
final class WrittenPlaces {

    private final String original;
    /** Where the statement starts in its own text's stream, as the edits count. */
    private final int from;
    /** How far the read text's start stands behind the written one's. */
    private final int moved;
    private final int line;
    private final int position;
    private final List<TextEdit> edits;

    /**
     * @param original the statement as written
     * @param from     where it starts in its stream
     * @param moved    how far the text it is read from starts behind that
     * @param line     the line it starts at
     * @param position its place in that line
     * @param edits    the edits made, in the order they stand
     */
    WrittenPlaces(final String original, final int from, final int moved, final int line, final int position,
                  final List<TextEdit> edits) {
        this.original = original;
        this.from = from;
        this.moved = moved;
        this.line = line;
        this.position = position;
        this.edits = edits;
    }

    /** Gives a word of the text read the line and the position it was written at. */
    void place(final WritableToken token) {
        final int written = Math.min(original.length(), writtenAt(token.getStartIndex() - moved) - from);
        int at = position;
        int row = line;
        for (int i = 0; i < written; i++) {
            if (original.charAt(i) == '\n') {
                row++;
                at = 0;
            } else {
                at++;
            }
        }
        token.setLine(row);
        token.setCharPositionInLine(at);
    }

    /** Where a character of the text read stood before the edits; one of a text written in stands where that is. */
    private int writtenAt(final int read) {
        int longer = 0;
        for (final TextEdit edit : edits) {
            final int start = edit.getFrom() + longer;
            if (read < start) {
                break;
            }
            if (read < start + edit.getText().length()) {
                return edit.getFrom();
            }
            longer += edit.getText().length() - (edit.getTo() + 1 - edit.getFrom());
        }
        return read - longer;
    }
}
