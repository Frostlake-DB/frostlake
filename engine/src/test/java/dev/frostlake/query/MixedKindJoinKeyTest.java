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

package dev.frostlake.query;

import dev.frostlake.executor.operators.JoinOperator;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An equality between two join columns of different kinds keys the join's hash path, and the keyed join answers what
 * the same join answers when every pair of rows is judged by the condition: a text beside a VARIANT, which compares as
 * its text — a string by its content, a number, a boolean, a JSON null, an array or an object by its text, neither
 * case nor a blank ignored; a number beside a VARIANT, which meets only the numbers of its value; and a text beside a
 * number, read as a number. Each pairing is asked both ways round, with either relation on the left, as an inner, a
 * left, a right and a full join, with and without a further condition, and as a comma join whose WHERE holds the
 * equality. Where a column holds a value the buckets cannot stand for, every pair is left to the condition, and the
 * answer — or the refusal — is the same.
 */
public class MixedKindJoinKeyTest extends MeasuredCellsTestSupport {

    private static final String[] JOINS = {"JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN"};

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE tx(id INT, s VARCHAR)");
        engine.execute("""
            INSERT INTO tx VALUES (1, 'abc'), (2, 'ABC'), (3, 'abc '), (4, '1'), (5, '1.0'), (6, ' 1'), (7, 'true'),
              (8, 'TRUE'), (9, 'null'), (10, '[1,2]'), (11, '{"a":1}'), (12, ''), (13, NULL), (14, '1.5'),
              (15, '12345678901234567890'), (16, '0.1'), (17, '1e+20'), (18, '0'), (19, '-0'), (20, '12'), (21, 'x'),
              (22, 'abc')""");
        engine.execute("CREATE TABLE va(id INT, v VARIANT)");
        engine.execute("""
            INSERT INTO va
            SELECT 101, PARSE_JSON('"abc"') UNION ALL SELECT 102, TO_VARIANT('ABC')
            UNION ALL SELECT 103, PARSE_JSON('"abc "') UNION ALL SELECT 104, PARSE_JSON('1')
            UNION ALL SELECT 105, PARSE_JSON('1.0') UNION ALL SELECT 106, TO_VARIANT(1::FLOAT)
            UNION ALL SELECT 107, PARSE_JSON('"1"') UNION ALL SELECT 108, PARSE_JSON('true')
            UNION ALL SELECT 109, PARSE_JSON('"true"') UNION ALL SELECT 110, PARSE_JSON('null')
            UNION ALL SELECT 111, PARSE_JSON('[1, 2]') UNION ALL SELECT 112, PARSE_JSON('{"a": 1}')
            UNION ALL SELECT 113, PARSE_JSON('""') UNION ALL SELECT 114, NULL
            UNION ALL SELECT 115, TO_VARIANT(1.5::NUMBER(3,1)) UNION ALL SELECT 116, PARSE_JSON('12345678901234567890')
            UNION ALL SELECT 117, TO_VARIANT(0.1::FLOAT) UNION ALL SELECT 118, PARSE_JSON('1e20')
            UNION ALL SELECT 119, PARSE_JSON('-0.0') UNION ALL SELECT 121, PARSE_JSON('"x"')
            UNION ALL SELECT 122, PARSE_JSON('"abc"') UNION ALL SELECT 123, PARSE_JSON('0')""");
        engine.execute("INSERT INTO va SELECT 120, 12");
        engine.execute("CREATE TABLE ar(id INT, ids ARRAY)");
        engine.execute("""
            INSERT INTO ar
            SELECT 500, ARRAY_CONSTRUCT('abc', 'x', '1', 1, 12, 1.5, PARSE_JSON('null'), ARRAY_CONSTRUCT(1, 2))
            UNION ALL SELECT 600, ARRAY_CONSTRUCT('ABC', 'abc', 0, OBJECT_CONSTRUCT('a', 1))
            UNION ALL SELECT 700, ARRAY_CONSTRUCT() UNION ALL SELECT 800, NULL""");
        engine.execute("CREATE TABLE nu(id INT, n NUMBER(38,2))");
        engine.execute("""
            INSERT INTO nu VALUES (201, 1), (202, 1.5), (203, 0), (204, 12), (205, NULL), (206, 0.1),
              (207, 12345678901234567890), (208, 1)""");
        engine.execute("CREATE TABLE fl(id INT, n FLOAT)");
        engine.execute("""
            INSERT INTO fl SELECT 301, 1::FLOAT UNION ALL SELECT 302, 0.1::FLOAT UNION ALL SELECT 303, -0.0::FLOAT
            UNION ALL SELECT 304, 'NaN'::FLOAT UNION ALL SELECT 305, 1e20::FLOAT UNION ALL SELECT 306, NULL
            UNION ALL SELECT 307, 1.5::FLOAT""");
        engine.execute("CREATE TABLE tn(id INT, s VARCHAR)");
        engine.execute("""
            INSERT INTO tn VALUES (401, '1'), (402, '1.0'), (403, ' 1 '), (404, '+1'), (405, '-0'), (406, '0'),
              (407, '1.50'), (408, '12'), (409, '0.1'), (410, '12345678901234567890'), (411, NULL), (412, '01'),
              (413, '100000000000000000000')""");
    }

    /** The pairs of ids a join answers, an id of a row that met none reading {@code n}. */
    private String pairs(final String from) {
        return answer("SELECT ARRAY_TO_STRING(ARRAY_SORT(ARRAY_AGG(COALESCE(x.id::VARCHAR, 'n') || '-' || "
            + "COALESCE(y.id::VARCHAR, 'n'))), ' ') FROM " + from);
    }

    /** The pairs a join answers, checking on the embedded engine that the join was keyed by {@code keyed}. */
    private String keyedPairs(final String from, final String keyed) {
        final String answered = pairs(from);
        if (!sessionLivesElsewhere()) {
            final String plan = engine.getExecutor().describeLastSelectPlan();
            assertTrue(plan.contains(keyed), plan);
        }
        return answered;
    }

    /**
     * Asserts the pairs a keyed join answers on the engine, where the account's own answer is not known to be the
     * same: the join runs on the account too, its answer unread.
     */
    private void assertEnginePairs(final String expected, final String from, final String keyed) {
        final String answered = keyedPairs(from, keyed);
        if (!isLiveSnowflake()) {
            assertEquals(expected, answered, from);
        }
    }

    /** The pairs a join answers, checking on the embedded engine that the join was not keyed. */
    private String unkeyedPairs(final String from) {
        final String answered = pairs(from);
        if (!sessionLivesElsewhere()) {
            final String plan = engine.getExecutor().describeLastSelectPlan();
            assertFalse(plan.contains("| HASH"), plan);
        }
        return answered;
    }

    /**
     * Asserts that a join of {@code x} and {@code y} on {@code equality} answers alike keyed and with every pair
     * judged by its condition — which an OR beside the equality makes it — in every shape: either relation on the
     * left, the four join types, a further condition, and the equality in a comma join's WHERE.
     *
     * @param hashed whether the embedded engine compares fewer pairs than the product of the two sides
     */
    private void assertKeyedAsJudged(final String x, final String y, final String equality, final String further,
                                     final boolean hashed) {
        final String[][] sides = {{x + " x", y + " y"}, {y + " y", x + " x"}};
        for (final String[] side : sides) {
            for (final String join : JOINS) {
                for (final String rest : new String[] {"", " AND " + further}) {
                    final String on = side[0] + " " + join + " " + side[1] + " ON ";
                    final String judged = unkeyedPairs(on + "(" + equality + " OR FALSE)" + rest);
                    final long before = JoinOperator.pairsCompared();
                    assertEquals(judged, keyedPairs(on + equality + rest, "| HASH "), on + equality + rest);
                    assertComparedPairs(before, side[0], side[1], hashed, on + equality + rest);
                }
            }
            final String comma = side[0] + ", " + side[1] + " WHERE ";
            assertEquals(pairs(comma + "(" + equality + " OR FALSE)"), keyedPairs(comma + equality, "| HASH "),
                comma + equality);
        }
    }

    /** Asserts how many pairs the last join compared: fewer than every pair when hashed, every pair otherwise. */
    private void assertComparedPairs(final long before, final String left, final String right, final boolean hashed,
                                     final String join) {
        if (sessionLivesElsewhere()) {
            return;
        }
        final long compared = JoinOperator.pairsCompared() - before;
        final long every = rowsOf(left) * rowsOf(right);
        if (hashed) {
            assertTrue(compared < every / 4, join + " compared " + compared + " of " + every);
        } else {
            assertEquals(every, compared, join);
        }
    }

    private long rowsOf(final String relation) {
        return Long.parseLong(answer("SELECT COUNT(*) FROM " + relation));
    }

    @Test
    public void aTextBesideAVariantKeysByTheVariantsText() {
        assertEnginePairs("1-101 1-122 10-111 11-112 12-113 14-115 15-116 16-117 17-118 18-119 18-123 2-102 20-120 "
            + "21-121 22-101 22-122 3-103 4-104 4-105 4-106 4-107 7-108 7-109 9-110",
            "tx x JOIN va y ON x.s = y.v", "| HASH S=V]");
        assertKeyedAsJudged("tx", "va", "x.s = y.v", "y.id - x.id <> 100", true);
        assertKeyedAsJudged("tx", "va", "y.v = x.s", "y.id - x.id <> 100", true);
    }

    @Test
    public void aTextBesideTheValuesOfAFlattenedArrayKeysByTheirText() {
        final String flattened = "(SELECT a.id * 10 + f.index AS id, f.value AS v FROM ar a, TABLE(FLATTEN(a.ids)) f)";
        assertEnginePairs("1-5000 1-6001 10-5007 11-6003 14-5005 18-6002 2-6000 20-5004 21-5001 22-5000 22-6001 "
            + "4-5002 4-5003 9-5006",
            "tx x JOIN " + flattened + " y ON x.s = y.v", "| HASH S=V]");
        assertKeyedAsJudged("tx", flattened, "x.s = y.v", "y.id - x.id <> 4999", true);
        assertKeyedAsJudged("tx", flattened, "y.v = x.s", "y.id - x.id <> 4999", true);
    }

    @Test
    public void aNumberBesideAVariantKeysByItsValue() {
        assertEnginePairs("201-104 201-105 201-106 202-115 203-119 203-123 204-120 206-117 207-116 208-104 208-105 "
            + "208-106",
            "nu x JOIN va y ON x.n = y.v", "| HASH N=V]");
        assertKeyedAsJudged("nu", "va", "x.n = y.v", "y.id - x.id <> -97", true);
        assertKeyedAsJudged("nu", "va", "y.v = x.n", "y.id - x.id <> -97", true);
        assertEnginePairs("301-104 301-105 301-106 302-117 303-119 303-123 305-118 307-115",
            "fl x JOIN va y ON x.n = y.v", "| HASH N=V]");
        assertKeyedAsJudged("fl", "va", "x.n = y.v", "y.id - x.id <> -197", true);
        assertKeyedAsJudged("fl", "va", "y.v = x.n", "y.id - x.id <> -197", true);
        final String flattened = "(SELECT a.id * 10 + f.index AS id, f.value AS v FROM ar a, TABLE(FLATTEN(a.ids)) f)";
        assertKeyedAsJudged("nu", flattened, "x.n = y.v", "y.id - x.id <> 4802", true);
    }

    @Test
    public void aTextOfPlainDigitsBesideANumberKeysByTheNumberItSpells() {
        assertEnginePairs("401-201 401-208 402-201 402-208 403-201 403-208 404-201 404-208 405-203 406-203 407-202 "
            + "408-204 409-206 410-207 412-201 412-208",
            "tn x JOIN nu y ON x.s = y.n", "| HASH S=N]");
        assertKeyedAsJudged("tn", "nu", "x.s = y.n", "y.id - x.id <> -200", true);
        assertKeyedAsJudged("tn", "nu", "y.n = x.s", "y.id - x.id <> -200", true);
        assertEnginePairs("401-301 402-301 403-301 404-301 405-303 406-303 407-307 409-302 412-301 413-305",
            "tn x JOIN fl y ON x.s = y.n", "| HASH S=N]");
        assertKeyedAsJudged("tn", "fl", "x.s = y.n", "y.id - x.id <> -100", true);
    }

    @Test
    public void aKeyedJoinComparesItsMatchesAndNotEveryPair() {
        engine.execute("CREATE TABLE kt AS SELECT SEQ4() AS id, 'k' || SEQ4() AS s FROM TABLE(GENERATOR(ROWCOUNT => 400))");
        engine.execute("CREATE TABLE kv AS SELECT SEQ4() AS id, TO_VARIANT('k' || SEQ4()) AS v,"
            + " ARRAY_CONSTRUCT('k' || SEQ4(), 'K' || SEQ4()) AS ids FROM TABLE(GENERATOR(ROWCOUNT => 400))");
        assertComparing(400, "400", "SELECT COUNT(*) FROM kt JOIN kv ON kt.s = kv.v");
        assertComparing(400, "400", "SELECT COUNT(*) FROM kt LEFT JOIN kv ON kv.v = kt.s");
        assertComparing(400, "400", "SELECT COUNT(*) FROM kt, kv WHERE kt.s = kv.v");
        assertComparing(160000, "400", "SELECT COUNT(*) FROM kt JOIN kv ON (kt.s = kv.v OR FALSE)");
        // The elements of an ARRAY column, flattened in a common table expression, joined to a text key.
        assertComparing(400, "400", """
            WITH element AS (SELECT kv.id, f.value AS code FROM kv, TABLE(FLATTEN(ids)) f)
            SELECT COUNT(*) FROM kt JOIN element ON kt.s = element.code""");
        // Two texts bucket whatever their case, so the cast key draws the pairs of k1 and K1 too.
        assertComparing(800, "400", """
            WITH element AS (SELECT kv.id, f.value AS code FROM kv, TABLE(FLATTEN(ids)) f)
            SELECT COUNT(*) FROM kt JOIN element ON kt.s = element.code::VARCHAR""");
    }

    /** Asserts a statement's answer and, on the embedded engine, how many pairs of rows its joins compared. */
    private void assertComparing(final long pairs, final String expected, final String sql) {
        final long before = JoinOperator.pairsCompared();
        assertEquals(expected, answer(sql), sql);
        if (!sessionLivesElsewhere()) {
            assertEquals(pairs, JoinOperator.pairsCompared() - before, sql);
        }
    }

    @Test
    public void aValueTheBucketsCannotStandForLeavesEveryPairToTheCondition() {
        // A BOOLEAN an array holds is carried bare, and so is a DATE a VARIANT column holds.
        final String booleans = "(SELECT a.id * 10 + f.index AS id, f.value AS v FROM"
            + " (SELECT 900 AS id, ARRAY_CONSTRUCT('abc', TRUE, 1) AS ids) a, TABLE(FLATTEN(a.ids)) f)";
        assertEnginePairs("1-9000 22-9000 4-9002 7-9001", "tx x JOIN " + booleans + " y ON x.s = y.v", "| HASH S=V]");
        assertKeyedAsJudged("tx", booleans, "x.s = y.v", "y.id - x.id <> 8999", false);
        assertEnginePairs("REFUSED Boolean value 'abc' is not recognized",
            "tx x JOIN " + booleans + " y ON y.v = x.s", "| HASH S=V]");
        assertKeyedAsJudged("tx", booleans, "y.v = x.s", "y.id - x.id <> 8999", false);
        engine.execute("CREATE TABLE vd(id INT, v VARIANT)");
        engine.execute("INSERT INTO vd SELECT 950, TO_VARIANT('2024-01-01'::DATE) UNION ALL SELECT 951,"
            + " PARSE_JSON('\"abc\"')");
        engine.execute("INSERT INTO tx VALUES (30, '2024-01-01'), (31, '2024-1-1')");
        assertEnginePairs("1-951 22-951 30-950", "tx x JOIN vd y ON x.s = y.v", "| HASH S=V]");
        assertKeyedAsJudged("tx", "vd", "x.s = y.v", "y.id - x.id <> 950", false);
        assertKeyedAsJudged("tx", "vd", "y.v = x.s", "y.id - x.id <> 950", false);
        // A text that is not written in plain digits reads as a number all the same, or refuses the statement.
        engine.execute("INSERT INTO tn VALUES (420, '1e0'), (421, '.5'), (422, '5.')");
        assertEnginePairs("401-201 401-208 402-201 402-208 403-201 403-208 404-201 404-208 405-203 406-203 407-202 "
            + "408-204 409-206 410-207 412-201 412-208 420-201 420-208", "tn x JOIN nu y ON x.s = y.n", "| HASH S=N]");
        assertKeyedAsJudged("tn", "nu", "x.s = y.n", "y.id - x.id <> -200", false);
        assertKeyedAsJudged("tn", "fl", "y.n = x.s", "y.id - x.id <> -100", false);
        assertEnginePairs("REFUSED Numeric value 'abc' is not recognized", "tx x JOIN nu y ON x.s = y.n",
            "| HASH S=N]");
        assertKeyedAsJudged("tx", "nu", "x.s = y.n", "y.id - x.id <> 200", false);
        assertKeyedAsJudged("tx", "fl", "y.n = x.s", "y.id - x.id <> 300", false);
    }

    @Test
    public void aPairTheComparisonReadsOtherwiseKeysNothing() {
        engine.execute("CREATE TABLE tc(id INT, s VARCHAR COLLATE 'en-ci')");
        engine.execute("INSERT INTO tc VALUES (1, 'abc'), (2, 'ABC'), (3, '1')");
        engine.execute("CREATE TABLE df(id INT, n DECFLOAT)");
        engine.execute("INSERT INTO df VALUES (1, 1), (2, 1.5)");
        assertEnginePairs("1-101 1-122 2-102 3-104 3-105 3-106 3-107", "tc x JOIN va y ON x.s = y.v", "ON x.s = y.v]");
        assertEnginePairs("REFUSED Failed to cast variant value \"abc\" to DECFLOAT", "df x JOIN va y ON x.n = y.v",
            "ON x.n = y.v]");
        assertEnginePairs("1-401 1-402 1-403 1-404 1-412 2-407", "df x JOIN tn y ON x.n = y.s", "ON x.n = y.s]");
        // The null-safe equality compares its arguments as they are.
        assertEnginePairs("1-101 1-122 13-114 2-102 21-121 22-101 22-122 3-103",
            "tx x JOIN va y ON EQUAL_NULL(x.s, y.v) AND y.id NOT IN (104, 105, 106, 107, 108, 109, 110, 111, 112,"
                + " 113, 115, 116, 117, 118, 119, 120, 123)", "ON EQUAL_NULL(x.s, y.v) AND y....]");
    }
}
