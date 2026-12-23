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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Functions that share a rule answer alike: positions, NULL formats, zero remainders, percentiles, equal members. */
public class SiblingFunctionAgreementTest extends BaseDatabaseTest {

    /** The first row's cells, each as its own text. */
    private String row(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValues().toString();
    }

    /** Every row's cells, each row as its own text. */
    private String rows(final String sql) {
        final List<String> out = new ArrayList<>();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.add(row.getValues().toString());
        }
        return out.toString();
    }

    @Test
    public void anAnchorMatchesWhereTheSearchBegins() {
        assertEquals("[aXc, b, 1, 2]", row("""
            SELECT REGEXP_REPLACE('abc', '^b', 'X', 2), REGEXP_SUBSTR('abc', '^b', 2),
                   REGEXP_COUNT('abc', '^b', 2), REGEXP_INSTR('abc', '^b', 2)"""));
        assertEquals("[aXc, 1, 2, b, 1]", row("""
            SELECT REGEXP_REPLACE('abc', '\\\\bb', 'X', 2), REGEXP_COUNT('abc', '\\\\bb', 2), REGEXP_INSTR('abc', '\\\\bb', 2),
                   REGEXP_SUBSTR('abc', '\\\\bb', 2), REGEXP_COUNT('ab ab', '\\\\Bb', 2)"""));
        assertEquals("[Xbc]", row("SELECT REGEXP_REPLACE('abc', '^a', 'X', 1)"));
    }

    @Test
    public void anAnchorMatchesOnceHoweverManyPlacesFollowIt() {
        assertEquals("[1, 1, aXab]", row("""
            SELECT REGEXP_COUNT('abab', '^b', 2), REGEXP_COUNT('abab', '\\\\bb', 2),
                   REGEXP_REPLACE('abab', '\\\\bb', 'X', 2)"""));
        assertEquals("[null, 1, Xaab, null, 0]", row("""
            SELECT REGEXP_SUBSTR('aab', '^a', 1, 2), REGEXP_COUNT('aaab', '^a'), REGEXP_REPLACE('aaab', '^a', 'X'),
                   REGEXP_SUBSTR('aaab', '^a', 2, 2), REGEXP_INSTR('aaab', '^a', 1, 2)"""));
    }

    @Test
    public void aWordBoundaryLaterInTheSubjectIsStillFound() {
        assertEquals("[ab X, ab, 4, 1]", row("""
            SELECT REGEXP_REPLACE('ab ab', '\\\\bab', 'X', 2), REGEXP_SUBSTR('ab ab', '\\\\bab', 2),
                   REGEXP_INSTR('ab ab', '\\\\bab', 2), REGEXP_COUNT('ab ab', '\\\\Bb', 2)"""));
    }

    @Test
    public void aLineAnchorMatchesWhereTheSearchBeginsUnderTheMultiLineParameter() {
        assertEquals("[a\nX, b]", row("""
            SELECT REGEXP_REPLACE('a\\nb', '^b', 'X', 3, 0, 'm'), REGEXP_SUBSTR('a\\nb', '^b', 2, 1, 'm')"""));
    }

    @Test
    public void replacingFromAPositionKeepsTheTextBeforeIt() {
        assertEquals("[abXa, aba]", row(
            "SELECT REGEXP_REPLACE('abaa', 'a', 'X', 2, 1), REGEXP_REPLACE('aba', 'a', 'X', 4)"));
        assertEquals("[a-b-c-, -, abc]", row("""
            SELECT REGEXP_REPLACE('abc', 'z*', '-', 2), REGEXP_REPLACE('', 'a*', '-'),
                   REGEXP_REPLACE('abc', 'a*', '-', 5)"""));
        assertEquals("[abcX]", row("SELECT REGEXP_REPLACE('abcb', 'b', 'X', 2, 2)"));
        assertEquals("[\uD83D\uDE00Xbc]", row("SELECT REGEXP_REPLACE('\uD83D\uDE00abc', 'a', 'X', 2)"));
    }

    @Test
    public void aFormatARowHoldsNullAnswersNull() {
        engine.execute("CREATE TABLE f (id INT, s VARCHAR)");
        engine.execute("INSERT INTO f VALUES (1, NULL), (2, '9')");
        assertEquals("[null, null, null, null, null]", row("""
            SELECT TO_NUMBER('1', s), TO_DECIMAL('1', s, 5, 1), TO_NUMERIC('1', s), TO_DOUBLE('1', s),
                   TO_DECFLOAT('1', s) FROM f WHERE id = 1"""));
        assertEquals("[null, null, null, null, null]", row("""
            SELECT TRY_TO_NUMBER('1', s), TRY_TO_DECIMAL('1', s, 5, 1), TRY_TO_NUMERIC('1', s), TRY_TO_DOUBLE('1', s),
                   TRY_TO_DECFLOAT('1', s) FROM f WHERE id = 1"""));
        assertEquals("[1, 1.0, 1.0, 1]", row("""
            SELECT TO_NUMBER('1', s), TO_DECIMAL('1', s, 5, 1), TO_DOUBLE('1', s), TO_DECFLOAT('1', s)
            FROM f WHERE id = 2"""));
    }

    @Test
    public void aFormatWrittenAsATypedNullAnswersNull() {
        assertEquals("[null, null, null, null]", row("""
            SELECT TO_NUMBER('12', NULL::VARCHAR), TO_DOUBLE('12', NULL::VARCHAR), TRY_TO_NUMBER('12', NULL::VARCHAR),
                   TO_DECFLOAT('12', NULL::VARCHAR)"""));
        assertEquals("[[null], [13]]", rows("""
            SELECT TO_NUMBER(s, f) FROM (SELECT '12' s, NULL::VARCHAR f UNION ALL SELECT '13', '99') ORDER BY s"""));
    }

    @Test
    public void aZeroFloatRemainderIsAPositiveZero() {
        engine.execute("CREATE TABLE r (a FLOAT, v VARIANT)");
        engine.execute("INSERT INTO r SELECT -7, TO_VARIANT(-7::FLOAT)");
        assertEquals("[0, 0, 0, 0.0]", row(
            "SELECT (a % 7)::VARCHAR, MOD(a, 7)::VARCHAR, (v % 7)::VARCHAR, a % 7 FROM r"));
        assertEquals("[0, -1]", row("SELECT (-7::FLOAT % 7)::VARCHAR, (-8::FLOAT % 7)::VARCHAR"));
    }

    @Test
    public void aDescendingPercentileReadsItsPlaceFromTheGreatestValue() {
        engine.execute("CREATE TABLE p (f FLOAT, n INT, s VARCHAR)");
        engine.execute("INSERT INTO p SELECT SEQ4() + 1, SEQ4() + 1, 10 + SEQ4() FROM TABLE(GENERATOR(ROWCOUNT => 11))");
        assertEquals("[2.0, 2.000, 11.000, 2.0]", row("""
            SELECT PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY f DESC),
                   PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY n DESC),
                   PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY s DESC),
                   PERCENTILE_CONT(0.1) WITHIN GROUP (ORDER BY f) FROM p"""));
        assertEquals("[2.0]", row("SELECT PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY f DESC) OVER () FROM p LIMIT 1"));
        assertEquals("[8.5, 8.500, 11.0, 1.0]", row("""
            SELECT PERCENTILE_CONT(0.25) WITHIN GROUP (ORDER BY f DESC),
                   PERCENTILE_CONT(0.25) WITHIN GROUP (ORDER BY n DESC),
                   PERCENTILE_CONT(0) WITHIN GROUP (ORDER BY f DESC),
                   PERCENTILE_CONT(1) WITHIN GROUP (ORDER BY f DESC) FROM p"""));
    }

    @Test
    public void arraysOverlapOnAnEqualNumberOfAnotherFamily() {
        assertEquals("[true, true, true, true, true]", row("""
            SELECT ARRAYS_OVERLAP([1], [1::FLOAT]), ARRAYS_OVERLAP([1::FLOAT], [1]), ARRAYS_OVERLAP([1.5], [1.5::FLOAT]),
                   ARRAYS_OVERLAP([{'a': 1}], [{'a': 1::FLOAT}]), ARRAY_CONTAINS(1::FLOAT::VARIANT, [1])"""));
        assertEquals("[false, false, false]", row("""
            SELECT ARRAYS_OVERLAP([1], [2::FLOAT]), ARRAYS_OVERLAP([1], ['1']), ARRAYS_OVERLAP([1], [TRUE])"""));
    }
}
