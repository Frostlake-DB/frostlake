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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A long {@code IN} list of literals answers what the same members compared one by one answer - TRUE, FALSE and
 * UNKNOWN, for IN and NOT IN, over whole numbers, decimals, floats, texts and NULLs, with a NULL or a member of
 * another kind in the list - while looking the subject up in the list hashed once, so that thousands of members
 * over many rows take a fraction of what comparing each took.
 */
public class LongInListTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void fill() {
        engine = new DatabaseEngine(new EngineConfig());
        engine.execute("CREATE DATABASE IN_DB");
        engine.execute("USE SCHEMA IN_DB.PUBLIC");
        engine.execute("CREATE TABLE T (I INT, D NUMBER(10,2), F FLOAT, S VARCHAR, B BOOLEAN)");
        engine.execute("INSERT INTO T VALUES (1, 1.00, 1.0, '1', TRUE), (2, 2.50, 2.5, 'two', FALSE),"
            + " (17, 17.00, 17.0, 'Seventeen', TRUE), (18, 18.01, 18.01, 'eighteen ', FALSE),"
            + " (NULL, NULL, NULL, NULL, NULL), (-3, -3.00, -3.0, '', TRUE), (40, 40.00, 40.0, 'm7', FALSE)");
    }

    @AfterEach
    public void shutDown() {
        engine.shutdown();
    }

    /** A column's answers to a condition, row by row in I's order, each as TRUE, FALSE or NULL. */
    private String answers(final String condition) {
        final StringBuilder all = new StringBuilder();
        for (final Row row : engine.execute("SELECT (" + condition + ") FROM T ORDER BY I NULLS LAST")
                .getResultSets().get(0).getRows()) {
            all.append(row.getValue(0)).append(' ');
        }
        return all.toString();
    }

    private static String list(final List<String> members) {
        return String.join(", ", members);
    }

    private static String chain(final String subject, final List<String> members) {
        final StringBuilder chain = new StringBuilder();
        for (final String member : members) {
            chain.append(chain.length() == 0 ? "" : " OR ").append(subject).append(" = ").append(member);
        }
        return chain.toString();
    }

    private void assertAsOneByOne(final String subject, final List<String> members) {
        assertEquals(answers(chain(subject, members)), answers(subject + " IN (" + list(members) + ")"),
            subject + " IN " + members);
        assertEquals(answers("NOT (" + chain(subject, members) + ")"),
            answers(subject + " NOT IN (" + list(members) + ")"), subject + " NOT IN " + members);
    }

    private static List<String> wholeNumbers() {
        final List<String> members = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            members.add(String.valueOf(i * 2 - 3));
        }
        return members;
    }

    private static List<String> texts() {
        final List<String> members = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            members.add("'m" + i + "'");
        }
        members.add("'two'");
        members.add("'seventeen'");
        members.add("'eighteen'");
        members.add("''");
        members.add("'1'");
        return members;
    }

    @Test
    public void aLongListAnswersAsItsMembersOneByOne() {
        for (final String subject : new String[] {"I", "D", "F", "S", "B", "I + 1", "I::VARCHAR", "S || ''"}) {
            if (!"B".equals(subject) && !subject.startsWith("S")) {
                assertAsOneByOne(subject, wholeNumbers());
            }
            if (!"F".equals(subject) && !"D".equals(subject) && !"I".equals(subject) && !"I + 1".equals(subject)
                    && !"B".equals(subject)) {
                assertAsOneByOne(subject, texts());
            }
        }
    }

    @Test
    public void aListWithANullOrAnotherKindOfMemberAnswersAsBefore() {
        final List<String> withNull = wholeNumbers();
        withNull.add(7, "NULL");
        assertAsOneByOne("I", withNull);
        final List<String> withDecimal = wholeNumbers();
        withDecimal.add("2.50");
        assertAsOneByOne("I", withDecimal);
        assertAsOneByOne("D", withDecimal);
        final List<String> withComputed = wholeNumbers();
        withComputed.add("16 + 1");
        assertAsOneByOne("I", withComputed);
        final List<String> textsWithNull = texts();
        textsWithNull.add("NULL");
        assertAsOneByOne("S", textsWithNull);
        final List<String> numberTexts = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            numberTexts.add("'" + i + "'");
        }
        assertAsOneByOne("S", numberTexts);
    }

    @Test
    public void thousandsOfMembersOverManyRowsAreLookedUp() {
        engine.execute("CREATE TABLE BIG (ID INT, NAME VARCHAR)");
        engine.execute("INSERT INTO BIG SELECT SEQ8(), 'n' || SEQ8() FROM TABLE(GENERATOR(ROWCOUNT => 200000))");
        final StringBuilder numbers = new StringBuilder();
        final StringBuilder names = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            numbers.append(i == 0 ? "" : ",").append(i * 40);
            names.append(i == 0 ? "" : ",").append("'n").append(i * 40).append('\'');
        }
        // Each query's fastest of three runs is timed, so that a pause of the machine in one run is not counted:
        // comparing each member again for each row takes many times the bound.
        final long millis = fastest(5000L, "SELECT COUNT(*) FROM BIG WHERE ID IN (" + numbers + ")")
            + fastest(195000L, "SELECT COUNT(*) FROM BIG WHERE ID NOT IN (" + numbers + ")")
            + fastest(5000L, "SELECT COUNT(*) FROM BIG WHERE NAME IN (" + names + ")");
        assertTrue(millis < 6000L, "three lists of 5,000 over 200,000 rows took " + millis + " ms at their fastest");
    }

    /** The fastest of three runs of a count, in milliseconds, each answering the count. */
    private long fastest(final long expected, final String sql) {
        long best = Long.MAX_VALUE;
        for (int run = 0; run < 3; run++) {
            final long started = System.nanoTime();
            assertEquals(expected, count(sql));
            best = Math.min(best, (System.nanoTime() - started) / 1_000_000L);
        }
        return best;
    }

    private long count(final String sql) {
        return ((Number) engine.execute(sql).getResultSets().get(0).getRows().get(0).getValue(0)).longValue();
    }
}
