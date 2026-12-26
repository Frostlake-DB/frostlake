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
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The quick stage of a parse ends a qualified name where no further part follows and carries it on at a dot before
 * a part, without weighing what may follow a name: every name is read as the full parse reads it, and a text the
 * full parse refuses is not read by the quick stage either.
 */
public class QualifiedNameQuickStageTest {

    private static FrostlakeParser parser(final String sql) {
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(sql));
        lexer.removeErrorListeners();
        final FrostlakeParser parser = new FrostlakeParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        return parser;
    }

    /** The text as the full parse reads it, with a prediction of its own that nothing replaces. */
    private static String fullReading(final String sql) {
        final FrostlakeParser full = parser(sql);
        ColdPrediction.arm(full);
        final String tree = full.sqlScript().toStringTree(full);
        assertEquals(0, full.getNumberOfSyntaxErrors(), sql);
        return tree;
    }

    private static String quickReading(final String sql) {
        final FrostlakeParser quick = parser(sql);
        quick.setErrorHandler(new BailErrorStrategy());
        quick.getInterpreter().setPredictionMode(PredictionMode.SLL);
        return quick.sqlScript().toStringTree(quick);
    }

    @Test
    public void namesAreReadAsTheFullParseReadsThem() {
        for (final String sql : new String[] {
            "SELECT a FROM t",
            "SELECT t.a, d.s.t.b FROM d.s.t",
            "SELECT * FROM d..t",
            "SELECT t.*, u.* EXCLUDE (x) FROM t JOIN u ON t.k = u.k",
            "SELECT s.NEXTVAL, d.s.seq.nextval FROM t",
            "SELECT v:a.b.c, t.v:a[0].b::INT, t.v['k'].x FROM t",
            "SELECT d.s.f(1), t.a.b FROM t",
            "SELECT t.$1, t.$2 FROM @st t",
            "SELECT \"my db\".\"s\".\"t\".\"c\", t.case, t.left FROM \"my db\".\"s\".\"t\" t",
            "INSERT INTO d.s.t (a, b) SELECT x.a, x.b FROM d.s.u x WHERE x.a IN (SELECT y.a FROM y)",
            "CREATE TABLE d.s.t (a INT, b VARCHAR DEFAULT d.s.seq.NEXTVAL)",
            "CALL d.s.p(1, t.a)",
            "ALTER TABLE d.s.t RENAME TO d.s.u",
            "SELECT 1 FROM t WHERE t.a = 1.5 AND t.b = .5 AND t.c = 1.",
            "SELECT t. FROM t",
        }) {
            assertEquals(fullReading(sql), quickReading(sql), sql);
        }
    }

    @Test
    public void aTextTheFullParseRefusesIsNotReadByTheQuickStage() {
        for (final String sql : new String[] {
            "SELECT * FROM d.s.",
            "SELECT * FROM d...t",
            "SELECT t.. FROM t",
            "SELECT a b c d FROM t",
            "SELECT t.(a) FROM t",
            "SELECT * FROM t.",
        }) {
            final FrostlakeParser full = parser(sql);
            ColdPrediction.arm(full);
            full.sqlScript();
            assertTrue(full.getNumberOfSyntaxErrors() > 0, "the full parse refuses: " + sql);
            assertThrows(ParseCancellationException.class, new Executable() {
                @Override
                public void execute() {
                    quickReading(sql);
                }
            }, sql);
        }
    }
}
