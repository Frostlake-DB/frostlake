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

import dev.frostlake.executor.expressions.ExpressionSource;
import dev.frostlake.executor.expressions.SourcePosition;
import org.antlr.v4.runtime.Token;

/**
 * The refusal of a time travel clause (AT, BEFORE, or AT/BEFORE after CHANGES) on a stream, in a FROM clause or as a
 * MERGE source: a compilation error naming the stream by its alias where it has one, by its own name otherwise, and
 * the place the reference starts - an IDENTIFIER() reference at its argument (live-verified, 1857 / 01000).
 * {@code SQL compilation error: Cannot select from stream MST: Selecting from streams with time travel is not
 * supported in line 1 position 14}
 */
public final class StreamTimeTravelRefusal {

    /** What follows the stream's name in the sentence. */
    public static final String SENTENCE = ": Selecting from streams with time travel is not supported in line ";

    private StreamTimeTravelRefusal() {
    }

    /**
     * @param streamName the stream's name
     * @param alias      the alias the statement gives it, or null
     * @param where      where the reference starts, or null where the statement does not say
     * @return the refusal
     */
    public static RuntimeException of(final String streamName, final String alias, final Token where) {
        // A view's body is compiled from its own text: its places count from where the body stands in the statement.
        final SourcePosition placed = where == null ? new SourcePosition(1, 0)
            : ExpressionSource.place(where.getLine(), where.getCharPositionInLine());
        final int[] shown = LeadingCommentOffset.rebase(placed.getLine(), placed.getCharPositionInLine());
        return new RuntimeException(SqlCompilationError.inline("Cannot select from stream "
            + (alias != null ? alias : streamName) + SENTENCE + shown[0] + " position " + shown[1]));
    }
}
