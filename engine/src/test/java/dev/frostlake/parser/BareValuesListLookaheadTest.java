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

import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenSource;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.tree.ParseTree;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A bare {@code FROM VALUES} list is read in time proportional to its length: a row that opens with a literal cell
 * is taken as the next row without the rest of the list being read ahead, and the list is read as it always was.
 */
public class BareValuesListLookaheadTest {

    private static final int ROWS = 2000;

    /** How many tokens the parser looked at, reading ahead included. */
    private long looked;

    private FrostlakeParser parser(final String sql, final PredictionMode mode) {
        looked = 0;
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(sql));
        lexer.removeErrorListeners();
        final FrostlakeParser parser = new FrostlakeParser(new CountingTokens(lexer));
        parser.removeErrorListeners();
        parser.getInterpreter().setPredictionMode(mode);
        return parser;
    }

    /** A token stream that counts every look at a token. */
    private final class CountingTokens extends CommonTokenStream {

        CountingTokens(final TokenSource source) {
            super(source);
        }

        @Override
        public Token LT(final int k) {
            looked++;
            return super.LT(k);
        }
    }

    private static String rows(final String row) {
        final StringBuilder list = new StringBuilder();
        for (int i = 0; i < ROWS; i++) {
            if (i > 0) {
                list.append(",\n");
            }
            list.append(row.replace("#", String.valueOf(i)));
        }
        return list.toString();
    }

    private void assertReadInLinearTime(final String sql, final PredictionMode mode) {
        final FrostlakeParser parser = parser(sql, mode);
        final FrostlakeParser.SqlScriptContext script = parser.sqlScript();
        assertEquals(0, parser.getNumberOfSyntaxErrors(), sql.substring(0, 60));
        final int tokens = parser.getTokenStream().size();
        assertTrue(looked < 60L * tokens, "looked at " + looked + " tokens to read " + tokens + " (" + mode + ")");
        assertEquals(ROWS, rowsOf(script), "every row of the list is a row");
    }

    /** How many rows the script's one bare VALUES list holds. */
    private static int rowsOf(final ParseTree tree) {
        if (tree instanceof FrostlakeParser.BareValueTupleListContext) {
            return ((FrostlakeParser.BareValueTupleListContext) tree).valueTuple().size();
        }
        int rows = 0;
        for (int i = 0; i < tree.getChildCount(); i++) {
            rows += rowsOf(tree.getChild(i));
        }
        return rows;
    }

    @Test
    public void rowsOfLiteralsAreNotReadAhead() {
        final String numbers = "SELECT * FROM VALUES " + rows("(#, 'a#', NULL, TRUE)") + ";";
        assertReadInLinearTime(numbers, PredictionMode.SLL);
        assertReadInLinearTime(numbers, PredictionMode.LL);
        final String strings = "INSERT OVERWRITE INTO t (a, b) WITH c AS (SELECT * FROM VALUES " + rows("('k#','NETWORK','')")
            + ") SELECT column1, column2 FROM c;";
        assertReadInLinearTime(strings, PredictionMode.SLL);
        assertReadInLinearTime(strings, PredictionMode.LL);
        assertReadInLinearTime("SELECT * FROM VALUES " + rows("(1.5)") + " AS v (x) ORDER BY 1", PredictionMode.SLL);
    }

    @Test
    public void aListIsReadAsItWasWhateverItsRowsOpenWith() {
        for (final String sql : new String[] {
            "SELECT * FROM VALUES (1, 'a'), (2, 'b'), (3, 'c')",
            "SELECT * FROM VALUES (1 + 1, 'a'), (-2, 'b'), (x, 'c'), ((SELECT 1), 'd'), (NULL, 'e')",
            "SELECT * FROM VALUES ('a'), ('b') AS v (s) JOIN u ON u.s = v.s",
            "SELECT * FROM VALUES (1), (2) v, t",
            "SELECT 1 WHERE 1 IN (SELECT * FROM VALUES (1), (2))",
        }) {
            final FrostlakeParser plain = parser(sql, PredictionMode.LL);
            // A parser that keeps a prediction of its own does not take the quick answer: the reading to compare with.
            ColdPrediction.arm(plain);
            final String expected = plain.sqlScript().toStringTree(plain);
            final FrostlakeParser quick = parser(sql, PredictionMode.SLL);
            assertEquals(expected, quick.sqlScript().toStringTree(quick), sql);
            final FrostlakeParser full = parser(sql, PredictionMode.LL);
            assertEquals(expected, full.sqlScript().toStringTree(full), sql);
        }
    }
}
