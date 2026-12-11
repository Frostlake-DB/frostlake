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
package dev.frostlake.parser;

import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.TokenStream;
import org.antlr.v4.runtime.atn.ATN;
import org.antlr.v4.runtime.atn.DecisionState;
import org.antlr.v4.runtime.atn.ParserATNSimulator;
import org.antlr.v4.runtime.atn.PredictionContextCache;
import org.antlr.v4.runtime.atn.StarLoopEntryState;
import org.antlr.v4.runtime.dfa.DFA;
import org.antlr.v4.runtime.misc.IntervalSet;

/**
 * A prediction that answers two decisions of the grammar without reading ahead, where the answer is certain, and
 * predicts everything else as ANTLR does.
 *
 * <p><b>The rows of a bare {@code FROM VALUES} list.</b> At each comma of such a list the grammar weighs another
 * row against the end of the list - a comma may also close a FROM clause, and what follows that may open with a
 * parenthesized row of expressions as well - and it tells the two apart only where the text ends, so every row of
 * a long list was read ahead to the list's end: four thousand rows took half a second. A comma followed by a
 * parenthesis and a literal that is a whole cell - {@code , (1,} or {@code , ('a')} - is the next row whichever way
 * it is weighed, since nothing else the comma may introduce opens that way and the grammar takes the row where
 * both read; there the answer is given at once.
 *
 * <p><b>The parts of a qualified name.</b> A name goes on only at a dot. Weighed by ANTLR, the end of a name is
 * judged against everything that may follow a name anywhere in the grammar, and what that judgement keeps for the
 * next time is half of the parser's whole prediction cache. Where the next token is no dot, or a dot before a
 * token no part of a name opens with, the name has ended; at a dot before a token a part opens with, the name goes
 * on - where both readings hold to the end the grammar takes the longer name, and where only the shorter one does,
 * the longer one faults. Both are answered at once in the quick stage of a parse only, which reports no fault of
 * its own and accepts no text it does not read whole: a text with a fault there is read again by the full parse,
 * whose prediction decides and words it as it always did.
 */
final class ShortcutPrediction extends ParserATNSimulator {

    /** The alternative of a loop that reads another item, and the one that leaves the loop. */
    private static final int ANOTHER = 1;
    private static final int LEAVE = 2;

    /** The decision of the bare list's loop and that of a name's parts, found once in the grammar's network. */
    private static final int LIST_LOOP = onlyDecision(FrostlakeParser.RULE_bareValueTupleList, false);
    private static final int NAME_LOOP = onlyDecision(FrostlakeParser.RULE_qualifiedName, true);

    /** The tokens a part of a name may open with. */
    private static final IntervalSet NAME_PART_OPENERS =
        FrostlakeParser._ATN.nextTokens(FrostlakeParser._ATN.ruleToStartState[FrostlakeParser.RULE_namePart]);

    /** Whether the parser is in the quick stage of a parse, which gives up on any fault. */
    private final boolean quick;

    private ShortcutPrediction(final Parser parser, final ATN atn, final DFA[] decisions,
                               final PredictionContextCache cache) {
        super(parser, atn, decisions, cache);
        this.quick = parser.getErrorHandler() instanceof BailErrorStrategy;
    }

    /**
     * The decision of a rule's loop, or -1 where the rule does not hold exactly one.
     *
     * @param rule the rule's index
     * @param loop whether the rule holds other decisions too, of which the loop's entry is the one meant
     */
    private static int onlyDecision(final int rule, final boolean loop) {
        final ATN atn = FrostlakeParser._ATN;
        int found = -1;
        int decisions = 0;
        for (int decision = 0; decision < atn.getNumberOfDecisions(); decision++) {
            final DecisionState state = atn.getDecisionState(decision);
            if (state.ruleIndex == rule && (!loop || state instanceof StarLoopEntryState)) {
                found = decision;
                decisions++;
            }
        }
        return decisions == 1 ? found : -1;
    }

    /**
     * Gives a parser that predicts in the ordinary way this prediction, keeping its cache and its mode. A parser
     * that was given a prediction of its own - one read for its faults, one that is profiled - keeps it.
     *
     * @param parser the parser entering a bare VALUES list or a qualified name
     */
    static void arm(final Parser parser) {
        final ParserATNSimulator current = parser.getInterpreter();
        if (current.getClass() != ParserATNSimulator.class) {
            return;
        }
        final ShortcutPrediction armed = new ShortcutPrediction(parser, parser.getATN(), current.decisionToDFA,
            current.getSharedContextCache());
        armed.setPredictionMode(current.getPredictionMode());
        parser.setInterpreter(armed);
    }

    @Override
    public int adaptivePredict(final TokenStream input, final int decision, final ParserRuleContext outerContext) {
        if (decision == LIST_LOOP && decision >= 0 && input.LA(1) == FrostlakeParser.COMMA
                && input.LA(2) == FrostlakeParser.LPAREN && isLiteral(input.LA(3)) && closesCell(input.LA(4))) {
            return ANOTHER;
        }
        if (quick && decision == NAME_LOOP && decision >= 0) {
            return input.LA(1) == FrostlakeParser.DOT && NAME_PART_OPENERS.contains(input.LA(2)) ? ANOTHER : LEAVE;
        }
        return super.adaptivePredict(input, decision, outerContext);
    }

    /** Whether a token is a literal that no table reference and no query opens with. */
    private static boolean isLiteral(final int type) {
        return type == FrostlakeParser.STRING_LITERAL || type == FrostlakeParser.INTEGER_LITERAL
            || type == FrostlakeParser.FLOAT_LITERAL || type == FrostlakeParser.NULL
            || type == FrostlakeParser.TRUE || type == FrostlakeParser.FALSE;
    }

    /** Whether a token ends a cell: the literal before it is the whole cell. */
    private static boolean closesCell(final int type) {
        return type == FrostlakeParser.COMMA || type == FrostlakeParser.RPAREN;
    }
}
