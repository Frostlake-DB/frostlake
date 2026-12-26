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

import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.SqlSyntaxException;

import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;

import java.util.Collections;

/**
 * A flow arrow in a request of several statements. The account's helper that runs such a request takes the arrow for
 * the start of a statement of its own: {@code select 3; select 1 ->> select 362} runs its two queries and then fails at
 * the arrow, {@code syntax error line 1 at position 0 unexpected '->>'.} (live-verified). A request of one chain runs
 * the chain, and a chain inside a block is the block's.
 */
final class ArrowInRequest {

    private ArrowInRequest() {
    }

    /**
     * The first chain of a request of several statements that writes an arrow: its first statement runs, and the
     * request fails there.
     *
     * @param request the parsed request
     * @param more    whether the request holds a statement past {@code request}
     * @return the chain, or null where the request is one statement or writes no arrow
     */
    static FrostlakeParser.FlowChainContext chainOf(final FrostlakeParser.SqlScriptContext request,
                                                    final boolean more) {
        if (request.flowChain().size() < 2 && !more) {
            return null;
        }
        for (final FrostlakeParser.FlowChainContext chain : request.flowChain()) {
            if (!chain.FLOW_ARROW().isEmpty()) {
                return chain;
            }
        }
        return null;
    }

    /**
     * The failure of the request at a chain's first arrow, quoted with what the chain writes after it.
     *
     * @param chain the chain (see {@link #chainOf})
     * @return the failure
     */
    static RuntimeException refusal(final FrostlakeParser.FlowChainContext chain) {
        final Token arrow = chain.FLOW_ARROW(0).getSymbol();
        final Token last = chain.getStop();
        // The separator that closes the statement is no part of it.
        final String written = arrow.getInputStream().getText(Interval.of(arrow.getStartIndex(),
            last.getType() == FrostlakeParser.SEMI ? last.getStartIndex() - 1 : last.getStopIndex()));
        final String line = "syntax error line 1 at position 0 unexpected '->>'.";
        return MultiStatementFailure.ofStatement(MultiStatementFailure.quoted(written),
            LeadingCommentOffset.rebase(arrow.getLine(), arrow.getCharPositionInLine()),
            new SqlSyntaxException(SqlCompilationError.of(line), Collections.singletonList(line), written));
    }
}
