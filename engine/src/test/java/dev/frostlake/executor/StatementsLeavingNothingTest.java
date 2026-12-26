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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which requests leave their session nothing to take along when it ends beside a transaction: one statement that
 * writes rows, begins or ends a transaction, or changes the session alone - and nothing that may create an object,
 * call a procedure or write a stage's files.
 */
public class StatementsLeavingNothingTest {

    @Test
    public void aStatementThatWritesRowsLeavesNothing() {
        for (final String sql : new String[] {
            "INSERT INTO t VALUES (1)",
            "INSERT INTO t (a, b) SELECT a, s.NEXTVAL FROM u",
            "INSERT OVERWRITE INTO t SELECT * FROM u",
            "INSERT ALL INTO a INTO b SELECT k FROM src",
            "UPDATE t SET a = 1 WHERE b = 2",
            "DELETE FROM t WHERE a IN (SELECT a FROM u)",
            "MERGE INTO t USING u ON t.k = u.k WHEN MATCHED THEN UPDATE SET v = u.v",
            "INSERT INTO \"D\".\"S\".\"T\" (\"A\") SELECT GET($1, 'A')::NUMBER(38,0) FROM"
                + " TABLE(DATA_SOURCE(TYPE => 'STREAMING'))",
            "INSERT INTO t SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))"}) {
            assertTrue(StatementsLeavingNothing.judged(sql), sql);
        }
    }

    @Test
    public void aTransactionsBeginAndEndLeaveNothingButTheTransaction() {
        for (final String sql : new String[] {"BEGIN", "BEGIN TRANSACTION", "START TRANSACTION", "BEGIN NAME t1",
            "COMMIT", "ROLLBACK", "COMMIT WORK"}) {
            assertTrue(StatementsLeavingNothing.judged(sql), sql);
        }
    }

    @Test
    public void aStatementThatChangesItsSessionAloneLeavesNothing() {
        for (final String sql : new String[] {"USE SCHEMA d.s", "USE ROLE r", "USE WAREHOUSE w", "SET v = 1",
            "UNSET v", "ALTER SESSION SET QUERY_TAG = 'x'", "ALTER SESSION UNSET QUERY_TAG"}) {
            assertTrue(StatementsLeavingNothing.judged(sql), sql);
        }
    }

    @Test
    public void whatMayCreateCallOrWriteFilesIsNotJudgedToLeaveNothing() {
        for (final String sql : new String[] {
            "CREATE TEMPORARY TABLE t (k INT)",
            "CREATE TABLE t (k INT)",
            "CREATE TEMPORARY STAGE s",
            "DROP TABLE t",
            "ALTER TABLE t ADD COLUMN c INT",
            "TRUNCATE TABLE t",
            "CALL p()",
            "BEGIN CREATE TEMPORARY TABLE t (k INT); END",
            "EXECUTE IMMEDIATE 'CREATE TEMPORARY TABLE t (k INT)'",
            "COPY INTO @st FROM t",
            "COPY INTO t FROM @st",
            "PUT file:///tmp/x @st",
            "INSERT INTO t SELECT * FROM TABLE(TO_QUERY('CALL p()'))",
            "INSERT INTO t SELECT SYSTEM$ABORT_SESSION(1)",
            "ALTER SESSION SET AUTOCOMMIT = FALSE",
            "INSERT INTO t VALUES (1); CREATE TEMPORARY TABLE u (k INT)",
            "SELECT 1",
            "this is no statement"}) {
            assertFalse(StatementsLeavingNothing.judged(sql), sql);
        }
    }

    @Test
    public void aTextTooLongToReadTwiceIsNotJudged() {
        final StringBuilder values = new StringBuilder("INSERT INTO t VALUES (0)");
        while (values.length() <= (1 << 16)) {
            values.append(", (1)");
        }
        assertFalse(StatementsLeavingNothing.judged(values.toString()));
        assertFalse(StatementsLeavingNothing.judged(null));
    }
}
