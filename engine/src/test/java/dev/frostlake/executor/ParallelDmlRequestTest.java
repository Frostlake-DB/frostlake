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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which requests may compute their changes beside other sessions' statements: one INSERT, UPDATE, DELETE or MERGE
 * that reaches nothing but tables' rows.
 */
public class ParallelDmlRequestTest extends BaseDatabaseTest {

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "judges this engine's own catalog");
    }

    private void candidate(final boolean expected, final String sql) {
        assertEquals(expected, ParallelDmlRequest.candidate(sql), sql);
    }

    private void rowsOnly(final boolean expected, final String sql) {
        assertEquals(expected, ParallelDmlRequest.reachesRowsOnly(engine.getCatalog(), sql, null), sql);
    }

    @Test
    public void oneDmlStatementIsACandidate() {
        candidate(true, "INSERT INTO t VALUES (1)");
        candidate(true, "INSERT INTO t SELECT a FROM u WHERE a > 1");
        candidate(true, "UPDATE t SET a = a + 1 WHERE a IN (SELECT a FROM u)");
        candidate(true, "DELETE FROM t WHERE a = 1");
        candidate(true, "MERGE INTO t USING u ON t.a = u.a WHEN MATCHED THEN UPDATE SET a = u.a");
        candidate(true, "INSERT OVERWRITE INTO t VALUES (1)");
        candidate(true, "INSERT ALL INTO t VALUES (a) INTO u VALUES (a) SELECT 1 a");
        candidate(true, "INSERT OVERWRITE FIRST WHEN a > 0 THEN INTO t ELSE INTO u SELECT 1 a");
        candidate(true, "TRUNCATE TABLE t");
        candidate(true, "TRUNCATE TABLE IF EXISTS t");
    }

    @Test
    public void whatIsMoreOrOtherThanOneDmlStatementIsNone() {
        candidate(false, "SELECT 1");
        candidate(false, "INSERT INTO t VALUES (1); INSERT INTO t VALUES (2)");
        candidate(false, "CREATE TABLE t2 AS SELECT 1 a");
        candidate(false, "CALL p()");
        candidate(false, "COPY INTO t FROM @stg");
        candidate(false, "DROP TABLE t");
        candidate(false, "BEGIN INSERT INTO t VALUES (1); END");
        candidate(false, "this is not sql");
    }

    @Test
    public void whatReadsOrMovesMoreThanRowsIsNone() {
        candidate(true, "INSERT INTO t VALUES (s.NEXTVAL)");
        candidate(false, "INSERT INTO t SELECT a FROM u AT (OFFSET => -60)");
        candidate(false, "INSERT INTO t SELECT a FROM u BEFORE (STATEMENT => 'x')");
        candidate(false, "INSERT INTO t SELECT $1 FROM @stg");
        candidate(false, "INSERT INTO t SELECT SYSTEM$WAIT(1)");
        candidate(false, "INSERT INTO t SELECT TO_QUERY('SELECT 1')");
    }

    @Test
    public void theNamesAStatementHoldsAreFollowed() {
        engine.execute("CREATE TABLE plain (a INT, b TIMESTAMP DEFAULT CURRENT_TIMESTAMP())");
        engine.execute("CREATE TABLE counted (id INT IDENTITY, a INT)");
        engine.execute("CREATE SEQUENCE sq");
        engine.execute("CREATE TABLE drawn (id INT DEFAULT sq.NEXTVAL, a INT)");
        engine.execute("CREATE TABLE src (a INT)");
        engine.execute("CREATE STREAM st ON TABLE src");
        engine.execute("CREATE VIEW v AS SELECT a FROM src");
        engine.execute("CREATE VIEW moving AS SELECT sq.NEXTVAL a");
        rowsOnly(true, "INSERT INTO plain (a) VALUES (1)");
        rowsOnly(true, "INSERT INTO plain (a) SELECT a FROM v");
        rowsOnly(true, "UPDATE plain SET a = a + 1");
        // An identity column and a sequence default only draw values.
        rowsOnly(true, "INSERT INTO counted (a) VALUES (1)");
        rowsOnly(true, "INSERT INTO drawn (a) VALUES (1)");
        engine.execute("CREATE VIEW over_stream AS SELECT a FROM st");
        // A stream over a table is read as a table is, through a view too; one over a view is not.
        rowsOnly(true, "INSERT INTO plain (a) SELECT a FROM over_stream");
        rowsOnly(true, "INSERT INTO plain (a) SELECT a FROM st");
        engine.execute("CREATE STREAM vst ON VIEW v");
        engine.execute("CREATE VIEW over_view_stream AS SELECT a FROM vst");
        rowsOnly(false, "INSERT INTO plain (a) SELECT a FROM vst");
        rowsOnly(false, "INSERT INTO plain (a) SELECT a FROM over_view_stream");
        rowsOnly(false, "INSERT INTO plain (a) SELECT a FROM moving");
    }
}
