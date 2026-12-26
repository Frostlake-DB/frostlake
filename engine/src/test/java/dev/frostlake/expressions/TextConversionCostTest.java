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

import dev.frostlake.ConstructedThrowables;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.ProbedWork;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A text converted for each row of a table costs no exception for a row: the exceptions a statement constructs
 * are those of the statement, the same number over a table three times the size. So a timestamp a VARIANT holds
 * as text, cast in a filter, a join over identifiers that start with a digit, and a conversion that answers NULL
 * for a text it cannot read all cost each row a reading of its text and nothing raised to be caught.
 *
 * <p>The engine is the test's own and runs each statement on the test's thread, which is the thread whose
 * exceptions are counted.
 */
public class TextConversionCostTest {

    private static final int FEW = 40;

    private static final int MANY = 120;

    private static final String[] TIMESTAMPS = {"2026-05-02 00:00:03.384", "2026-05-02T00:00:03.384Z",
        "2026-05-02T00:00:03.384+02:00", "2026-05-02T00:00:03", "2026-05-02 00:00:03 +0200", "2026-05-02"};

    private static final String[] UNREADABLE = {"not a value", "2026-13-45 99:99", "12:99", "1.2.3", "", "0x", "maybe"};

    @TempDir
    private Path scratch;

    private DatabaseEngine engine;

    @BeforeEach
    public void createTheTables() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE cost_db");
        run("USE DATABASE cost_db");
        run("CREATE SCHEMA cost_schema");
        run("USE SCHEMA cost_schema");
        fill("few", FEW);
        fill("many", MANY);
    }

    @AfterEach
    public void shutTheEngineDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    /** A table of {@code rows} rows: a VARIANT holding a timestamp as text, an unreadable text and an identifier. */
    private void fill(final String suffix, final int rows) {
        run("CREATE TABLE events_" + suffix + " (id INT, doc VARIANT, raw VARCHAR, host VARCHAR)");
        run("CREATE TABLE hosts_" + suffix + " (host VARCHAR, level INT)");
        final StringBuilder events = new StringBuilder("INSERT INTO events_" + suffix
            + " SELECT column1, PARSE_JSON(column2), column3, column4 FROM VALUES ");
        final StringBuilder hosts = new StringBuilder("INSERT INTO hosts_" + suffix + " VALUES ");
        for (int i = 0; i < rows; i++) {
            final String host = (i % 10) + "ae720bf9ab" + i;
            events.append(i == 0 ? "" : ", ").append('(').append(i).append(", '{\"seen\": \"")
                .append(TIMESTAMPS[i % TIMESTAMPS.length]).append("\", \"score\": \"").append(i).append(".5\"}', '")
                .append(UNREADABLE[i % UNREADABLE.length]).append("', '").append(host).append("')");
            hosts.append(i == 0 ? "" : ", ").append("('").append(host).append("', ").append(i % 4).append(')');
        }
        run(events.toString());
        run(hosts.toString());
    }

    /** The exceptions the statement constructs over the small tables and over the large ones. */
    private int[] constructed(final String statement, final String expectedFew, final String expectedMany)
            throws Exception {
        final int[] counts = new int[2];
        final String[] suffixes = {"few", "many"};
        final String[] expected = {expectedFew, expectedMany};
        for (int size = 0; size < suffixes.length; size++) {
            final String sql = statement.replace("#", suffixes[size]);
            final String answer = expected[size];
            final List<String> thrown = ConstructedThrowables.during(scratch, new ProbedWork() {
                @Override
                public void run() {
                    final ResultSet result = engine.executeQuery(sql);
                    assertEquals(answer, String.valueOf(result.getRows().get(0).getValues()), sql);
                }
            });
            counts[size] = thrown.size();
        }
        return counts;
    }

    @Test
    public void aTimestampHeldAsTextIsCastInAFilterAtNoExceptionForARow() throws Exception {
        assumeTrue(ConstructedThrowables.recorded());
        final int[] counts = constructed("""
            SELECT COUNT(*) FROM events_#
            WHERE doc:seen::TIMESTAMP_NTZ >= CAST('2026-01-01 00:00:00.000' AS TIMESTAMP_NTZ)
              AND doc:seen::TIMESTAMP_LTZ IS NOT NULL
              AND doc:seen::TIMESTAMP_TZ IS NOT NULL
              AND doc:seen::DATE = '2026-05-02'::DATE
              AND doc:score::NUMBER(10,1) >= 0.5
              AND doc:score::FLOAT >= 0.5""", "[" + FEW + "]", "[" + MANY + "]");
        assertEquals(counts[0], counts[1], "the exceptions constructed do not grow with the rows");
    }

    @Test
    public void identifiersStartingWithADigitAreJoinedAtNoExceptionForARow() throws Exception {
        assumeTrue(ConstructedThrowables.recorded());
        final int[] counts = constructed("""
            SELECT COUNT(*) FROM events_# e JOIN hosts_# h ON e.host = h.host""",
            "[" + FEW + "]", "[" + MANY + "]");
        assertEquals(counts[0], counts[1], "the exceptions constructed do not grow with the rows");
    }

    @Test
    public void aTextNoConversionReadsIsAnsweredNullAtNoExceptionForARow() throws Exception {
        assumeTrue(ConstructedThrowables.recorded());
        final int[] counts = constructed("""
            SELECT COUNT(*), COUNT(TRY_CAST(raw AS DATE)), COUNT(TRY_CAST(raw AS TIME)),
                   COUNT(TRY_CAST(raw AS TIMESTAMP_NTZ)), COUNT(TRY_CAST(raw AS TIMESTAMP_LTZ)),
                   COUNT(TRY_CAST(raw AS TIMESTAMP_TZ)), COUNT(TRY_CAST(raw AS NUMBER(10,2))),
                   COUNT(TRY_CAST(raw AS INT)), COUNT(TRY_CAST(raw AS FLOAT)), COUNT(TRY_CAST(raw AS DECFLOAT)),
                   COUNT(TRY_CAST(raw AS BOOLEAN)), COUNT(TRY_TO_DATE(raw)), COUNT(TRY_TO_TIME(raw)),
                   COUNT(TRY_TO_TIMESTAMP(raw)), COUNT(TRY_TO_TIMESTAMP_LTZ(raw)), COUNT(TRY_TO_TIMESTAMP_TZ(raw)),
                   COUNT(TRY_TO_DATE(raw, 'AUTO')), COUNT(TRY_TO_TIMESTAMP(raw, 'AUTO')), COUNT(TRY_TO_NUMBER(raw)),
                   COUNT(TRY_TO_DECIMAL(raw, 10, 2)), COUNT(TRY_TO_DOUBLE(raw)), COUNT(TRY_TO_DECFLOAT(raw)),
                   COUNT(TRY_TO_BOOLEAN(raw))
            FROM events_#""",
            "[" + FEW + ", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]",
            "[" + MANY + ", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]");
        assertEquals(counts[0], counts[1], "the exceptions constructed do not grow with the rows");
    }
}
