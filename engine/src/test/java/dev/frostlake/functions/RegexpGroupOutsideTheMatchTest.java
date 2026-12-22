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

package dev.frostlake.functions;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.BaseDatabaseTest;
import org.junit.jupiter.api.Test;

/**
 * A capture group that took no part in a match — the optional {@code (x)?} of {@code (x)?b} matched against
 * {@code abc} — is the empty text for REGEXP_SUBSTR and REGEXP_SUBSTR_ALL, not NULL, and stands for REGEXP_INSTR
 * at the position the search started from, under either return option and for any occurrence, wherever the match
 * itself stands. A group that did take part answers its own text and place, and a group number the pattern does not
 * hold answers NULL for REGEXP_SUBSTR.
 */
public class RegexpGroupOutsideTheMatchTest extends BaseDatabaseTest {

    private String scalar(final String sql) {
        final Object value = engine.executeQuery(sql).getRows().get(0).getValue(0);
        return value == null ? null : value.toString();
    }

    @Test
    public void substrAnswersTheEmptyText() {
        assertEquals("", scalar("SELECT REGEXP_SUBSTR('abc', '(x)?b', 1, 1, 'e')"));
        assertEquals("text",
            scalar("SELECT IFF(REGEXP_SUBSTR('abc', '(x)?b', 1, 1, 'e') IS NULL, 'null', 'text')"));
        assertEquals("0", scalar("SELECT LENGTH(REGEXP_SUBSTR('abc', '(x)?b', 1, 1, 'e'))"));
    }

    @Test
    public void substrAllAnswersTheEmptyTextForEachMatch() {
        assertEquals("[\"\",\"\"]", scalar("SELECT TO_JSON(REGEXP_SUBSTR_ALL('abcb', '(x)?b', 1, 1, 'e'))"));
    }

    @Test
    public void instrAnswersTheFirstPositionUnderEitherOption() {
        assertEquals("1", scalar("SELECT REGEXP_INSTR('abc', '(x)?b', 1, 1, 0, 'e')"));
        assertEquals("1", scalar("SELECT REGEXP_INSTR('abc', '(x)?b', 1, 1, 1, 'e')"));
        assertEquals("1", scalar("SELECT REGEXP_INSTR('zabc', '(x)?b', 1, 1, 0, 'e')"));
        assertEquals("1", scalar("SELECT REGEXP_INSTR('zzabc', '(x)?b', 1, 1, 0, 'e')"));
    }

    @Test
    public void instrAnswersThePositionTheSearchStartedFrom() {
        assertEquals("3", scalar("SELECT REGEXP_INSTR('zzabc', '(x)?b', 3, 1, 0, 'e')"));
        assertEquals("3", scalar("SELECT REGEXP_INSTR('zzabc', '(x)?b', 3, 1, 1, 'e')"));
        // A later occurrence is placed there too, not where it matched.
        assertEquals("1", scalar("SELECT REGEXP_INSTR('zzabczb', '(x)?b', 1, 2, 0, 'e')"));
    }

    @Test
    public void substrOfAGroupThePatternDoesNotHoldIsNull() {
        assertEquals(null, scalar("SELECT REGEXP_SUBSTR('abc', '(a)', 1, 1, 'e', 5)"));
    }

    @Test
    public void aTrailingGroupOutsideTheMatchAnswersAlike() {
        assertEquals("1", scalar("SELECT REGEXP_INSTR('abc', 'b(x)?', 1, 1, 0, 'e')"));
        assertEquals("1", scalar("SELECT REGEXP_INSTR('abc', 'b(x)?', 1, 1, 1, 'e')"));
    }

    @Test
    public void aGroupOfTheMatchAnswersItsOwnTextAndPlace() {
        assertEquals("b", scalar("SELECT REGEXP_SUBSTR('abc', '(x)?(b)', 1, 1, 'e', 2)"));
        assertEquals("2", scalar("SELECT REGEXP_INSTR('abc', '(x)?(b)', 1, 1, 0, 'e', 2)"));
    }

    @Test
    public void replaceWritesNothingForTheGroup() {
        assertEquals("a[]c", scalar("SELECT REGEXP_REPLACE('abc', '(x)?b', '[\\\\1]')"));
    }
}
