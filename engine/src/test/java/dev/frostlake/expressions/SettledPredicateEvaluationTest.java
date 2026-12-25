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

package dev.frostlake.expressions;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.executor.expressions.ExpressionEvaluatorVisitor;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A filter over a table's rows settles, for each of its nodes, what no row decides - where a column reference
 * reads its value, that a comparison's two values are compared as they are read, what a literal and a constant
 * timestamp shifted by an interval are, the members an IN's subquery answered - and a row then costs its columns'
 * reads and its comparisons: a statement asks its nodes the same number of questions over a table three times the
 * size. What a row decides is decided for each row as before, and counted for each: a NULL subject of an IN over a
 * subquery, a VARIANT beside a typed value, a text under a collation, a subquery that reads the row around it, a
 * constant that cannot be read.
 *
 * <p>The engine is the test's own and runs each statement on the test's thread, which is the thread whose
 * questions are counted.
 */
public class SettledPredicateEvaluationTest {

    private static final int FEW = 40;

    private static final int MANY = 120;

    private DatabaseEngine engine;

    @BeforeEach
    public void createTheTables() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE settled_db");
        run("USE DATABASE settled_db");
        run("CREATE SCHEMA settled_schema");
        run("USE SCHEMA settled_schema");
        fill("few", FEW);
        fill("many", MANY);
        run("CREATE TABLE hosts (host INT, tag VARCHAR, gone BOOLEAN, grp VARCHAR)");
        run("INSERT INTO hosts SELECT SEQ4() * 2, 't' || MOD(SEQ4(), 3), MOD(SEQ4(), 5) = 0, 'g' || MOD(SEQ4(), 4)"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 30))");
        run("CREATE TABLE none (host INT, tag VARCHAR)");
    }

    @AfterEach
    public void shutTheEngineDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    /** The words a statement is refused in, whether the engine answers them or raises them. */
    private String refusalOf(final String sql) {
        try {
            final ExecutionResult result = engine.execute(sql);
            assertTrue(!result.isSuccess(), sql + " was answered");
            return result.getErrorMessage();
        } catch (final RuntimeException refused) {
            return refused.getMessage();
        }
    }

    /** A query's rows, cells joined by a comma and rows by a bar. */
    private String answer(final String sql) {
        final StringBuilder rows = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            final StringBuilder cells = new StringBuilder();
            for (final Object value : row.getValues()) {
                cells.append(cells.length() > 0 ? ", " : "").append(value);
            }
            rows.append(rows.length() > 0 ? " | " : "").append(cells);
        }
        return rows.toString();
    }

    /**
     * A table of {@code rows} rows: a number, a group of four, a state, a flag, a level of five, a timestamp ninety
     * minutes after the row before, a name compared without regard to case, a VARIANT holding a number and a text, a
     * text that spells a number in its first six rows, and a text that is NULL in every third row.
     */
    private void fill(final String suffix, final int rows) {
        run("CREATE TABLE events_" + suffix + " (id INT, grp VARCHAR, state VARCHAR, gone BOOLEAN, level INT,"
            + " at TIMESTAMP_NTZ, name VARCHAR COLLATE 'en-ci', v VARIANT, txt VARCHAR, opt VARCHAR)");
        run("INSERT INTO events_" + suffix + " SELECT SEQ4(), 'g' || MOD(SEQ4(), 4),"
            + " IFF(MOD(SEQ4(), 7) = 0, 'FIXED', 'ACTIVE'), MOD(SEQ4(), 11) = 0, MOD(SEQ4(), 5),"
            + " DATEADD(minute, SEQ4() * 90, '2026-05-25 00:00:00'::TIMESTAMP_NTZ),"
            + " IFF(MOD(SEQ4(), 2) = 0, 'ONE', 'one'),"
            + " PARSE_JSON('{\"n\": ' || SEQ4() || ', \"s\": \"s' || MOD(SEQ4(), 6) || '\"}'),"
            + " IFF(SEQ4() < 6, SEQ4()::VARCHAR, 'x' || SEQ4()), IFF(MOD(SEQ4(), 3) = 0, NULL, 'o' || MOD(SEQ4(), 4))"
            + " FROM TABLE(GENERATOR(ROWCOUNT => " + rows + "))");
    }

    /**
     * A call of a function that only its node and its arguments' static types can refuse is judged for the first row
     * that reaches it; one whose check computes a constant, or over a subquery, for each.
     */
    @Test
    public void aCallsArgumentsAreJudgedOnce() {
        run("CREATE TABLE words_few AS SELECT SEQ4() AS n, 'w' || SEQ4() AS w FROM TABLE(GENERATOR(ROWCOUNT => 40))");
        run("CREATE TABLE words_many AS SELECT SEQ4() AS n, 'w' || SEQ4() AS w FROM TABLE(GENERATOR(ROWCOUNT => 120))");
        final String[] calls = {"UPPER(w)", "SUBSTR(w, 1, 2)", "CONCAT(LOWER(w), '-', LENGTH(w))", "ROUND(n, 1)",
            "DATEADD(day, n, '2026-01-01'::DATE)"};
        for (final String call : calls) {
            assertEquals(judged(call, "few"), judged(call, "many"), call);
        }
        assertEquals(80, judged("ROUND(n, 1, 'HALF_TO_EVEN')", "many") - judged("ROUND(n, 1, 'HALF_TO_EVEN')", "few"));
    }

    private long judged(final String call, final String suffix) {
        final long before = ExpressionEvaluatorVisitor.nodeQuestionsAsked();
        run("SELECT " + call + " FROM words_" + suffix);
        return ExpressionEvaluatorVisitor.nodeQuestionsAsked() - before;
    }

    /** The questions a statement over one of the two tables asks of its nodes, its answer asserted. */
    private long asked(final String statement, final String suffix, final String expected) {
        final long before = ExpressionEvaluatorVisitor.nodeQuestionsAsked();
        assertEquals(expected, answer(String.format(statement, "events_" + suffix)), statement);
        return ExpressionEvaluatorVisitor.nodeQuestionsAsked() - before;
    }

    /** Asserts a statement's answer over each table, and that it asks its nodes the same over both. */
    private void assertAskedOnce(final String statement, final String overFew, final String overMany) {
        final long few = asked(statement, "few", overFew);
        final long many = asked(statement, "many", overMany);
        assertTrue(few > 0, "nothing was asked by " + statement);
        assertEquals(few, many, "questions asked of its nodes over three times the rows by " + statement);
    }

    /** Asserts a statement's answer over each table, and that a number of its rows are each judged in full. */
    private void assertAskedOfRows(final String statement, final String overFew, final String overMany,
                                   final long moreRows, final long questionsARow) {
        final long few = asked(statement, "few", overFew);
        final long many = asked(statement, "many", overMany);
        assertEquals(few + moreRows * questionsARow, many, "questions asked for each row by " + statement);
    }

    @Test
    public void aConjunctionOfColumnsAndConstantsAsksItsNodesOnce() {
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE grp = 'g3'", "10", "30");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE state = 'ACTIVE' AND gone = FALSE", "31", "93");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE grp = 'g3' AND state = 'ACTIVE' AND gone = FALSE"
            + " AND at >= CAST('2026-05-27 00:00:00.000' AS TIMESTAMP_NTZ) - INTERVAL '1 DAY'", "5", "20");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE level >= 2 AND level <> 3 AND id < 100 AND 'g1' <> grp"
            + " AND at < '2026-06-02 00:00:00'::TIMESTAMP_NTZ", "12", "30");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE level::VARCHAR = '2' AND id::NUMBER(10,2) < 50"
            + " AND v:n::INT >= 3 AND at::DATE = '2026-05-25'::DATE", "2", "2");
    }

    @Test
    public void aFilterOverANamedRelationAndAJoinAskTheirNodesOnce() {
        assertAskedOnce("WITH c AS (SELECT * FROM %s WHERE grp = 'g3') SELECT level, COUNT(*) FROM c x"
            + " WHERE x.state = 'ACTIVE' AND x.gone = FALSE GROUP BY level ORDER BY 1",
            "0, 1 | 1, 1 | 2, 1 | 3, 2 | 4, 2", "0, 4 | 1, 4 | 2, 5 | 3, 5 | 4, 4");
        assertAskedOnce("SELECT COUNT(*) FROM %s e JOIN hosts h ON h.host = e.id AND h.grp = 'g2'"
            + " WHERE e.state = 'ACTIVE' AND h.gone = FALSE AND e.level >= 1", "3", "5");
        assertAskedOnce("SELECT COUNT(*), MAX(n), MIN(s) FROM (SELECT id, v:n::INT AS n, v:s::VARCHAR AS s, level,"
            + " state FROM %s WHERE state = 'ACTIVE' AND gone = FALSE)", "31, 39, s0", "93, 118, s0");
        assertAskedOnce("SELECT id, grp AS g, g || '!' AS h, level + 1 AS l, l * 2 FROM %s WHERE id < 3 ORDER BY id",
            "0, g0, g0!, 1, 2 | 1, g1, g1!, 2, 4 | 2, g2, g2!, 3, 6",
            "0, g0, g0!, 1, 2 | 1, g1, g1!, 2, 4 | 2, g2, g2!, 3, 6");
    }

    @Test
    public void aListOfLiteralsIsLookedUpInWhateverItsLength() {
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE level IN (1, 3) AND grp IN ('g1', 'g2', 'g3')"
            + " AND state NOT IN ('FIXED', 'GONE')", "11", "32");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE opt IN ('o1', 'o2') OR NOT (opt IN ('o1', 'o2'))", "26", "80");
        assertEquals("3", answer("SELECT COUNT(*) FROM events_few WHERE id IN (3, 4.0, '5')"));
        assertEquals("13", answer("SELECT COUNT(*) FROM events_few WHERE opt NOT IN ('o1', 'o2', 'o3') OR opt IN ('o1')"));
        assertEquals("0", answer("SELECT COUNT(*) FROM events_few WHERE opt NOT IN ('o1', NULL)"));
        assertEquals("Numeric value 'x' is not recognized",
            refusalOf("SELECT COUNT(*) FROM events_few WHERE id IN (1, 'x')"));
    }

    @Test
    public void anINOverASubqueryThatReadsNothingOfTheRowIsLookedUpInItsMembers() {
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE id IN (SELECT host FROM hosts WHERE tag = 't1')", "7", "10");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE grp = 'g2' AND id IN (SELECT host FROM hosts WHERE grp = 'g2'"
            + " AND host IN (SELECT host FROM hosts WHERE gone = FALSE))", "0", "0");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE id NOT IN (SELECT host FROM hosts)"
            + " AND id IN (SELECT host + 1 FROM hosts)", "20", "30");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE id IN (SELECT host FROM none)"
            + " OR grp IN (SELECT grp FROM hosts WHERE host < 3)", "20", "60");
    }

    @Test
    public void aNullSubjectACollationAndTheRowAroundAreJudgedForEachRow() {
        // A third of the rows hold no value to look up: each is judged as a NULL beside the members is.
        assertAskedOfRows("SELECT COUNT(*) FROM %s WHERE opt IN (SELECT 'o' || host FROM hosts WHERE host < 3)",
            "13", "40", 26, 1);
        assertAskedOfRows("SELECT COUNT(*) FROM %s WHERE opt NOT IN (SELECT 'o' || host FROM hosts WHERE host < 3)",
            "13", "40", 26, 1);
        assertAskedOfRows("SELECT COUNT(*) FROM %s WHERE opt NOT IN (SELECT IFF(host = 0, NULL, 'o' || host)"
            + " FROM hosts WHERE host < 3)", "0", "0", 26, 1);
        // A name compared without regard to case is compared with each member by its collation.
        assertAskedOfRows("SELECT COUNT(*) FROM %s WHERE name IN (SELECT 'one' FROM hosts)", "40", "120", 80, 1);
        // A subquery that reads the row around it is answered for that row.
        assertAskedOfRows("SELECT COUNT(*) FROM %s o WHERE o.id IN (SELECT h.host FROM hosts h WHERE h.grp = o.grp)",
            "5", "8", 80, 1);
    }

    @Test
    public void aTextUnderACollationAndAColumnOfNullsAreSettledToo() {
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE name = 'One' AND opt = 'o1'", "7", "20");
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE opt = 'o1' OR opt <> 'o1'", "26", "80");
        assertEquals("0", answer("SELECT COUNT(*) FROM events_few WHERE opt = NULL OR NULL = opt OR opt <> NULL"));
        assertEquals("40, 14, 26", answer("SELECT COUNT(*), COUNT_IF((opt = 'o1') IS NULL), COUNT_IF(opt >= 'o0')"
            + " FROM events_few"));
    }

    @Test
    public void aValueARowCannotCompareIsRefusedWhenARowReachesIt() {
        assertAskedOnce("SELECT COUNT(*) FROM %s WHERE id < 6 AND txt = id", "6", "6");
        assertEquals("Numeric value 'x6' is not recognized", refusalOf("SELECT COUNT(*) FROM events_many WHERE txt = id"));
        assertEquals("6", answer("SELECT COUNT(*) FROM events_many WHERE txt = id AND id < 6"));
        assertEquals("0", answer("SELECT COUNT(*) FROM none WHERE tag = 5 AND host = 'x'"));
    }

    @Test
    public void aConstantThatCannotBeReadIsRefusedForEachRowThatReachesIt() {
        assertEquals("0", answer("SELECT COUNT(*) FROM events_many WHERE id < 0"
            + " AND at >= CAST('never' AS TIMESTAMP_NTZ) - INTERVAL '1 DAY'"));
        assertEquals("0", answer("SELECT COUNT(*) FROM events_many WHERE at >= CAST('never' AS TIMESTAMP_NTZ)"
            + " - INTERVAL '1 DAY' AND id < 0"));
        assertEquals("Timestamp 'never' is not recognized", refusalOf("SELECT COUNT(*) FROM events_many WHERE id < 3"
            + " AND at >= CAST('never' AS TIMESTAMP_NTZ) - INTERVAL '1 DAY'"));
        run("CREATE TABLE none_at (at TIMESTAMP_NTZ)");
        assertEquals("0", answer("SELECT COUNT(*) FROM none_at WHERE at >= CAST('never' AS TIMESTAMP_NTZ)"
            + " - INTERVAL '1 DAY'"));
    }

    @Test
    public void aVariantBesideATypedValueIsConvertedForEachRow() {
        assertAskedOfRows("SELECT COUNT(*) FROM %s WHERE v:n = id AND v:s = 's1'", "7", "20", 80, 5);
        assertEquals("1", answer("SELECT COUNT(*) FROM events_few WHERE v:n = '7' AND v:s <> 7::VARCHAR"));
    }

    @Test
    public void aTimestampShiftedByAnIntervalIsReadUnderTheSessionOfItsStatement() {
        final String counted = "SELECT COUNT(*) FROM zoned WHERE at >= CAST('2026-05-26 00:00:00' AS TIMESTAMP_LTZ)"
            + " - INTERVAL '12 HOUR'";
        run("ALTER SESSION SET TIMEZONE = 'UTC'");
        run("CREATE TABLE zoned (at TIMESTAMP_LTZ)");
        run("INSERT INTO zoned SELECT DATEADD(hour, SEQ4(), '2026-05-25 00:00:00 +0000'::TIMESTAMP_LTZ)"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 48))");
        assertEquals("36", answer(counted));
        run("ALTER SESSION SET TIMEZONE = 'Asia/Tokyo'");
        assertEquals("45", answer(counted));
        run("ALTER SESSION SET TIMEZONE = 'America/Los_Angeles'");
        assertEquals("29", answer(counted));
        assertEquals("29, 19", answer("SELECT COUNT_IF(at >= CAST('2026-05-26 00:00:00' AS TIMESTAMP_LTZ)"
            + " - INTERVAL '12 HOUR'), COUNT_IF(at < CAST('2026-05-25 00:00:00' AS TIMESTAMP_LTZ) + INTERVAL '12 HOUR')"
            + " FROM zoned"));
    }

    @Test
    public void aCastsTargetFollowsTheMappingOfABareTimestamp() {
        run("ALTER SESSION SET TIMEZONE = 'Asia/Tokyo'");
        run("ALTER SESSION SET TIMESTAMP_TYPE_MAPPING = 'TIMESTAMP_NTZ'");
        assertEquals("TIMESTAMP_NTZ(9)[SB16], 2026-05-25T00:00", answer("SELECT SYSTEM$TYPEOF(at::TIMESTAMP),"
            + " at::TIMESTAMP FROM events_few WHERE id = 0"));
        run("ALTER SESSION SET TIMESTAMP_TYPE_MAPPING = 'TIMESTAMP_LTZ'");
        assertEquals("TIMESTAMP_LTZ(9)[SB16], 2026-05-25T00:00+09:00", answer("SELECT SYSTEM$TYPEOF(at::TIMESTAMP),"
            + " at::TIMESTAMP FROM events_few WHERE id = 0"));
    }
}
