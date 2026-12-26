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

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Which statements reach a handler that may act outside the engine (see {@link ReadOnlyBodies#reachesHandler}), and
 * so are computed once holding the data instead of beside other sessions' statements: those that call a function
 * written in Java, JavaScript, Python or Scala and not declared IMMUTABLE, in their own text or through a SQL
 * function, a view, a policy or a column default. Every other statement reads and computes beside the others as
 * before: one that calls built-in functions, SQL functions, or handlers declared IMMUTABLE.
 */
public class HandlerReachTest extends BaseDatabaseTest {

    private static final String JAVA = """
        LANGUAGE JAVA %s HANDLER = 'H.f' AS $$ class H { public static int f(int x) { return x; } } $$
        """;

    @Override
    protected void setupTest() {
        assumeFalse(isLiveSnowflake(), "the judgement reads the engine's own catalog");
        engine.execute("CREATE OR REPLACE TABLE hrt (a INT)");
        engine.execute("CREATE OR REPLACE TABLE hru (a INT)");
        engine.execute("CREATE OR REPLACE FUNCTION hr_acts(x INT) RETURNS INT " + JAVA.formatted(""));
        engine.execute("CREATE OR REPLACE FUNCTION hr_pure(x INT) RETURNS INT " + JAVA.formatted("IMMUTABLE"));
        engine.execute("CREATE OR REPLACE FUNCTION hr_sql(x INT) RETURNS INT AS 'ABS(x) + 1'");
        engine.execute("CREATE OR REPLACE FUNCTION hr_over_sql(x INT) RETURNS INT AS 'hr_sql(x) + hr_pure(x)'");
        engine.execute("CREATE OR REPLACE FUNCTION hr_wraps(x INT) RETURNS INT AS 'hr_acts(x) + 1'");
        engine.execute("CREATE OR REPLACE FUNCTION hr_wraps_twice(x INT) RETURNS INT AS 'hr_wraps(x) + 1'");
        engine.execute("CREATE OR REPLACE VIEW hr_plain_view AS SELECT hr_sql(a) AS a FROM hrt");
        engine.execute("CREATE OR REPLACE VIEW hr_view AS SELECT hr_wraps_twice(a) AS a FROM hrt");
    }

    private void reaches(final boolean expected, final String sql) {
        assertEquals(expected, ReadOnlyBodies.reachesHandler(engine.getCatalog(), sql, null), sql);
    }

    /** Whether a query reads without holding the data, and a DML statement computes beside the others. */
    private void beside(final boolean expected, final String sql) {
        if (sql.startsWith("SELECT")) {
            assertEquals(expected, ParallelReadRequest.candidate(sql) && ParallelReadRequest.reachesRowsOnly(
                engine.getCatalog(), sql, null, "TEST_DB", "TEST_SCHEMA"), sql);
        } else {
            assertEquals(expected, ParallelDmlRequest.candidate(sql)
                && ParallelDmlRequest.reachesRowsOnly(engine.getCatalog(), sql, null), sql);
        }
        assertEquals(!expected, ParallelDmlRequest.reachesHandler(engine.getCatalog(), sql, null), sql);
    }

    @Test
    public void aStatementThatCallsNoHandlerReachesNone() {
        reaches(false, "SELECT a FROM hrt");
        reaches(false, "SELECT ABS(a), UPPER('x'), COUNT(*) FROM hrt GROUP BY 1");
        reaches(false, "SELECT hr_sql(a) FROM hrt");
        reaches(false, "SELECT a FROM hr_plain_view");
        reaches(false, "INSERT INTO hru SELECT hr_sql(a) FROM hrt");
    }

    @Test
    public void aHandlerDeclaredImmutableIsNone() {
        reaches(false, "SELECT hr_pure(a) FROM hrt");
        reaches(false, "SELECT hr_over_sql(a) FROM hrt");
        reaches(false, "UPDATE hru SET a = hr_pure(a)");
    }

    @Test
    public void aHandlerIsReachedThroughEveryBodyAStatementsNamesStandFor() {
        reaches(true, "SELECT hr_acts(a) FROM hrt");
        reaches(true, "SELECT \"HR_ACTS\"(a) FROM hrt");
        reaches(true, "SELECT hr_wraps(a) FROM hrt");
        reaches(true, "SELECT hr_wraps_twice(a) FROM hrt");
        reaches(true, "SELECT a FROM hr_view");
        reaches(true, "SELECT a FROM IDENTIFIER('hr_view')");
        reaches(true, "DELETE FROM hru WHERE a IN (SELECT a FROM hr_view)");
        reaches(true, "CREATE TABLE made AS SELECT a FROM hr_view");
    }

    @Test
    public void aHandlerInAPolicyIsReachedThroughTheTableItGuards() {
        engine.execute("CREATE OR REPLACE TABLE hr_masked (a INT)");
        engine.execute("CREATE OR REPLACE MASKING POLICY hr_mask AS (v INT) RETURNS INT -> hr_wraps(v)");
        engine.execute("ALTER TABLE hr_masked MODIFY COLUMN a SET MASKING POLICY hr_mask");
        engine.execute("CREATE OR REPLACE TABLE hr_rows (a INT)");
        engine.execute("CREATE OR REPLACE ROW ACCESS POLICY hr_guard AS (v INT) RETURNS BOOLEAN -> hr_acts(v) > 0");
        engine.execute("ALTER TABLE hr_rows ADD ROW ACCESS POLICY hr_guard ON (a)");
        try {
            reaches(true, "SELECT a FROM hr_masked");
            reaches(true, "SELECT COUNT(*) FROM hr_rows");
            reaches(true, "INSERT INTO hru SELECT a FROM hr_masked");
            reaches(false, "SELECT a FROM hrt");
        } finally {
            engine.execute("ALTER TABLE hr_masked MODIFY COLUMN a UNSET MASKING POLICY");
            engine.execute("ALTER TABLE hr_rows DROP ROW ACCESS POLICY hr_guard");
        }
    }

    @Test
    public void aFunctionOfAnyHandlerLanguageCounts() {
        engine.execute("CREATE OR REPLACE FUNCTION hr_js(x FLOAT) RETURNS FLOAT LANGUAGE JAVASCRIPT AS 'return X;'");
        engine.execute("""
            CREATE OR REPLACE FUNCTION hr_js_pure(x FLOAT) RETURNS FLOAT LANGUAGE JAVASCRIPT IMMUTABLE AS 'return X;'
            """);
        engine.execute("""
            CREATE OR REPLACE FUNCTION hr_py(x INT) RETURNS INT LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            HANDLER = 'f' AS 'def f(x): return x'
            """);
        engine.execute("""
            CREATE OR REPLACE FUNCTION hr_scala(x INT) RETURNS INT LANGUAGE SCALA RUNTIME_VERSION = '2.12'
            HANDLER = 'H.f' AS 'object H { def f(x: Int): Int = x }'
            """);
        reaches(true, "SELECT hr_js(a) FROM hrt");
        reaches(false, "SELECT hr_js_pure(a) FROM hrt");
        reaches(true, "SELECT hr_py(a) FROM hrt");
        reaches(true, "SELECT hr_scala(a) FROM hrt");
    }

    @Test
    public void onlyAStatementThatReachesAHandlerLeavesTheOthersWaiting() {
        beside(true, "SELECT SUM(a) FROM hrt");
        beside(true, "SELECT hr_sql(a) FROM hrt");
        beside(true, "SELECT hr_pure(a), hr_over_sql(a) FROM hr_plain_view");
        beside(true, "INSERT INTO hru SELECT hr_sql(a) FROM hrt");
        beside(true, "UPDATE hru SET a = hr_pure(a) WHERE a IN (SELECT a FROM hr_plain_view)");
        beside(true, "DELETE FROM hru WHERE hr_over_sql(a) > 0");
        beside(true, "MERGE INTO hru USING hrt ON hru.a = hrt.a WHEN MATCHED THEN UPDATE SET a = hr_sql(hrt.a)");

        beside(false, "SELECT hr_acts(a) FROM hrt");
        beside(false, "SELECT a FROM hr_view");
        beside(false, "INSERT INTO hru SELECT hr_wraps(a) FROM hrt");
        beside(false, "UPDATE hru SET a = hr_acts(a)");
        beside(false, "DELETE FROM hru WHERE hr_wraps_twice(a) > 0");
        beside(false, "MERGE INTO hru USING hr_view v ON hru.a = v.a WHEN MATCHED THEN UPDATE SET a = v.a");
    }

    @Test
    public void aDefaultThatReachesAHandlerCountsForTheStatementsThatWriteItsTable() {
        engine.execute("CREATE OR REPLACE FUNCTION hr_later(x INT) RETURNS INT AS 'x + 1'");
        engine.execute("CREATE OR REPLACE TABLE hr_filled (a INT, b INT DEFAULT hr_later(1))");
        beside(true, "INSERT INTO hr_filled (a) SELECT a FROM hrt");
        // The function a default calls may be made anew over a handler once the table stands.
        engine.execute("CREATE OR REPLACE FUNCTION hr_later(x INT) RETURNS INT AS 'hr_acts(x) + 1'");
        beside(false, "INSERT INTO hr_filled (a) SELECT a FROM hrt");
        beside(true, "INSERT INTO hru SELECT a FROM hrt");
    }
}
