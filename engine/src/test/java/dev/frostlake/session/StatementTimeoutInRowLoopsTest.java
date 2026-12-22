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
package dev.frostlake.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * A statement's timeout ends it inside the loop over its rows, whatever stage the loop belongs to: an aggregation,
 * a sort, a window, a set operation and the row loops of UPDATE, DELETE, MERGE, INSERT ... SELECT and CREATE TABLE
 * AS are ended as a join's is, and a DML so ended leaves the table as it was. Each statement here takes many times
 * its one-second timeout to finish, so the only way it ends within the test is by being ended.
 */
public class StatementTimeoutInRowLoopsTest {

    /**
     * A value that costs enough for the table's rows to take many seconds together - well past the bound
     * {@link #assertTimesOut} holds an ended statement to, which a statement that ran to its end before its timeout
     * was noticed would pass otherwise. An ended statement takes its timeout and little more, however busy the
     * machine, since the timeout is measured on the clock.
     */
    private static final String COSTLY = costly("PAYLOAD");

    private DatabaseEngine engine;

    private static String costly(final String operand) {
        String nested = operand;
        for (int i = 0; i < 120; i++) {
            nested = "SHA2(" + nested + ", 512)";
        }
        return nested;
    }

    @BeforeEach
    public void fill() {
        engine = new DatabaseEngine(new EngineConfig());
        engine.execute("CREATE DATABASE SLOW_DB");
        engine.execute("USE SCHEMA SLOW_DB.PUBLIC");
        engine.execute("CREATE TABLE BIG (ID INT, PAYLOAD VARCHAR)");
        engine.execute("INSERT INTO BIG SELECT SEQ8(), 'p' || SEQ8() FROM TABLE(GENERATOR(ROWCOUNT => 150000))");
        engine.execute("CREATE TABLE COPY_OF (ID INT, PAYLOAD VARCHAR)");
        engine.execute("ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = 1");
    }

    @AfterEach
    public void shutDown() {
        engine.shutdown();
    }

    private void assertTimesOut(final String sql) {
        final long started = System.nanoTime();
        final RuntimeException ended = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql);
        assertTrue(String.valueOf(ended.getMessage()).contains("timeout"), sql + ": " + ended.getMessage());
        final long seconds = (System.nanoTime() - started) / 1_000_000_000L;
        assertTrue(seconds < 10, sql + " was ended only after " + seconds + " s");
    }

    private long count(final String sql) {
        engine.execute("ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = 0");
        try {
            return ((Number) engine.execute(sql).getResultSets().get(0).getRows().get(0).getValue(0)).longValue();
        } finally {
            engine.execute("ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = 1");
        }
    }

    @Test
    public void anAggregationIsEnded() {
        assertTimesOut("SELECT COUNT(DISTINCT " + COSTLY + ") FROM BIG");
        assertTimesOut("SELECT ID % 7, MAX(" + COSTLY + ") FROM BIG GROUP BY 1");
    }

    @Test
    public void aSortAndAWindowAreEnded() {
        assertTimesOut("SELECT COUNT(*) FROM (SELECT ID FROM BIG ORDER BY " + COSTLY + ")");
        assertTimesOut("SELECT MAX(R) FROM (SELECT ROW_NUMBER() OVER (ORDER BY " + COSTLY + ") R FROM BIG)");
    }

    @Test
    public void aSetOperationAndAFilterAreEnded() {
        assertTimesOut("SELECT COUNT(*) FROM (SELECT " + COSTLY + " FROM BIG UNION SELECT PAYLOAD FROM BIG)");
        assertTimesOut("SELECT COUNT(*) FROM BIG WHERE " + COSTLY + " = 'x'");
    }

    @Test
    public void anUpdateIsEndedAndChangesNothing() {
        assertTimesOut("UPDATE BIG SET PAYLOAD = " + COSTLY);
        assertEquals(150000, count("SELECT COUNT(*) FROM BIG WHERE PAYLOAD = 'p' || ID"));
    }

    @Test
    public void aDeleteAndAMergeAreEndedAndChangeNothing() {
        assertTimesOut("DELETE FROM BIG WHERE " + COSTLY + " <> 'x'");
        assertEquals(150000, count("SELECT COUNT(*) FROM BIG"));
        assertTimesOut("MERGE INTO BIG T USING (SELECT ID, " + COSTLY + " H FROM BIG) S ON T.ID = S.ID"
            + " WHEN MATCHED THEN UPDATE SET PAYLOAD = S.H");
        assertEquals(150000, count("SELECT COUNT(*) FROM BIG WHERE PAYLOAD = 'p' || ID"));
    }

    @Test
    public void anInsertFromAQueryAndACreateTableAsAreEnded() {
        assertTimesOut("INSERT INTO COPY_OF SELECT ID, " + COSTLY + " FROM BIG");
        assertEquals(0, count("SELECT COUNT(*) FROM COPY_OF"));
        assertTimesOut("CREATE TABLE MADE AS SELECT ID, " + COSTLY + " H FROM BIG");
        assertEquals(0, count("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_NAME = 'MADE'"));
    }
}
