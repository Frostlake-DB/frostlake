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
package dev.frostlake.ddl;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/** Where an ALTER is refused that a statement runs into, and the lines told after its first fault. */
public class AlterFurtherLinesTest extends MeasuredCellsTestSupport {

    private static final String ERROR = "REFUSED SQL compilation error:";

    @Test
    public void aStatementRunIntoAPropertyList() {
        assertLines("ALTER DYNAMIC TABLE d SET COMMENT='y' SET COMMENT='z'", 26, "COMMENT");
        assertLines("ALTER DYNAMIC TABLE d SET COMMENT='y' SELECT 1", 26, "COMMENT");
        assertLines("ALTER DYNAMIC TABLE d SET COMMENT='y' x", 26, "COMMENT");
        assertLines("ALTER MATERIALIZED VIEW v SET COMMENT='y' SET COMMENT='z'", 30, "COMMENT");
        assertLines("ALTER EXTERNAL TABLE e SET COMMENT='y' SET COMMENT='z'", 23, "SET");
        assertLines("ALTER EXTERNAL TABLE e SET COMMENT='y' x", 23, "SET");
        assertLines("ALTER TABLE t SET COMMENT='y' UNSET COMMENT", 36, "COMMENT");
        assertLines("ALTER SCHEMA s SET TAG t1 = 'a' SELECT 1", 19, "TAG", 23, "t1");
    }

    @Test
    public void aHybridTableTellsWhatFollows() {
        assertLines("ALTER HYBRID TABLE h SET COMMENT='y' SET COMMENT='z'", 6, "HYBRID", 37, "SET");
        assertLines("ALTER HYBRID TABLE h SET COMMENT='y' x", 6, "HYBRID", 38, "<EOF>");
        assertLines("ALTER HYBRID TABLE h SET COMMENT='y' FOO = 1", 6, "HYBRID");
    }

    @Test
    public void aWordAfterATagWantsItsValue() {
        assertLines("ALTER SNAPSHOT d SET TAG t = 'v' x", 25, "t", 34, "<EOF>");
        assertLines("ALTER CONNECTION d SET TAG t = 'v' x", 27, "t", 36, "<EOF>");
        assertLines("ALTER SNAPSHOT d SET TAG t = 'v' COMMENT = 'c'", 25, "t");
        assertLines("ALTER SEMANTIC VIEW d SET TAG t = 'v' COMMENT = 'c'", 22, "SET");
    }

    @Test
    public void theEndIsToldAfterTheWord() {
        assertLines("ALTER SEMANTIC VIEW x ADD x", 26, "x", 27, "<EOF>");
        assertLines("ALTER foo bar SET X = -abc", 23, "abc", 26, "<EOF>");
    }

    @Test
    public void aBindInACommentIsNotSet() {
        assertAnswer(ERROR + " | Bind variable v not set.", "ALTER foo bar SET COMMENT = :v");
    }

    @Test
    public void aSemanticViewsTagsReachATable() {
        engine.execute("CREATE TABLE afl_t (a INT)");
        engine.execute("CREATE TAG afl_tag");
        assertAnswer("Statement executed successfully.", "ALTER SEMANTIC VIEW afl_t SET TAG afl_tag = 'v'");
        assertAnswer("v", "SELECT SYSTEM$GET_TAG('afl_tag', 'afl_t', 'TABLE')");
    }

    @Test
    public void aConnectionsKindMayBeQuoted() {
        assertEngineAnswer("Connection AFL_C successfully created.", "CREATE \"CONNECTION\" afl_c");
        assertLines("CREATE \"connection\" afl_c", 7, "\"connection\"");
    }

    private void assertLines(final String sql, final Object... lines) {
        final StringBuilder expected = new StringBuilder(ERROR);
        for (int i = 0; i < lines.length; i += 2) {
            expected.append(" | syntax error line 1 at position ").append(lines[i]).append(" unexpected '")
                .append(lines[i + 1]).append("'.");
        }
        assertAnswer(expected.toString(), sql);
    }
}
