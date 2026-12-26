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

import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.SqlCharStream;

import org.antlr.v4.runtime.CommonTokenStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The quick stage of a query's parse - a view's definition, a CTE's body - reads a well-formed query exactly as the
 * full parse does, and gives up on anything else so that the full parse reads and words it.
 */
public class QuickSelectParseTest {

    private static String fullParse(final String sql) {
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(sql));
        lexer.removeErrorListeners();
        final FrostlakeParser parser = new FrostlakeParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        return parser.selectStatement().toStringTree(parser);
    }

    private static void assertReadAlike(final String sql) {
        final FrostlakeParser.SelectStatementContext quick = QuickSelectParse.of(sql);
        assertNotNull(quick, sql);
        final FrostlakeParser names = new FrostlakeParser(null);
        assertEquals(fullParse(sql), quick.toStringTree(names), sql);
    }

    @Test
    public void aWellFormedQueryIsReadAsTheFullParseReadsIt() {
        assertReadAlike("SELECT 1");
        assertReadAlike("SELECT a, b + 1 AS c FROM d.s.t WHERE a IN (1, 2) AND NOT b IS NULL ORDER BY 1 DESC LIMIT 5");
        assertReadAlike("WITH c AS (SELECT k, SUM(v) s FROM t GROUP BY k HAVING SUM(v) > 0) "
            + "SELECT c.k, ROW_NUMBER() OVER (PARTITION BY c.k ORDER BY c.s) FROM c JOIN u ON u.k = c.k "
            + "QUALIFY ROW_NUMBER() OVER (ORDER BY c.s) = 1");
        assertReadAlike("SELECT * FROM VALUES (1, 'a'), (2, 'b') AS v (k, s)");
        assertReadAlike("SELECT v:a.b[0]::VARCHAR, CASE WHEN x THEN 1 ELSE 2 END FROM t, LATERAL FLATTEN(input => t.v) f");
        assertReadAlike("SELECT a FROM t UNION ALL SELECT b FROM u EXCEPT SELECT c FROM w");
    }

    @Test
    public void aQueryWithAFaultIsLeftToTheFullParse() {
        assertNull(QuickSelectParse.of("SELECT FROM"));
        assertNull(QuickSelectParse.of("SELECT a FROM t WHERE"));
        assertNull(QuickSelectParse.of("SELECT 'unclosed FROM t"));
        assertNull(QuickSelectParse.of("SELECT a FROM (SELECT b FROM t"));
    }
}
