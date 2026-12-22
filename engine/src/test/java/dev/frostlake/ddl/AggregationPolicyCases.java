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
package dev.frostlake.ddl;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The relations the aggregation policy tests query, g under a policy of three rows a group, and what they assert. */
abstract class AggregationPolicyCases extends BaseDatabaseTest {

    static final String PREFIX = "SQL compilation error: ";
    static final String REQUIRED = PREFIX + "Aggregation policy violation: aggregation required.";
    static final String SUBQUERY_REQUIRED = PREFIX + "Aggregation policy violation: aggregation required in subquery.";

    /** The refusal of a construct no policed relation may be read with. */
    static String unsupported(final String construct) {
        return PREFIX + "Aggregation with " + construct
            + " is not supported when the datasets have aggregation constraint attached.";
    }

    @Override
    protected void setupTest() {
        engine.execute("CREATE AGGREGATION POLICY ap_3 AS () RETURNS AGGREGATION_CONSTRAINT"
            + " -> AGGREGATION_CONSTRAINT(MIN_GROUP_SIZE => 3)");
        engine.execute("CREATE AGGREGATION POLICY ap_none AS () RETURNS AGGREGATION_CONSTRAINT"
            + " -> NO_AGGREGATION_CONSTRAINT()");
        engine.execute("CREATE TABLE g (dept VARCHAR, sal NUMBER, eid NUMBER)");
        engine.execute("INSERT INTO g VALUES ('a',10,1),('a',20,2),('a',30,3),('a',40,4),"
            + "('b',50,5),('b',60,6),('c',70,7),('c',80,8)");
        engine.execute("CREATE TABLE open_t (dept VARCHAR, title VARCHAR)");
        engine.execute("INSERT INTO open_t VALUES ('a','x'),('b','y'),('b','z'),('d','w')");
        engine.execute("CREATE VIEW v AS SELECT dept, sal FROM g");
        engine.execute("CREATE VIEW halves AS SELECT dept AS d, MOD(eid, 2) AS odd FROM g");
        engine.execute("ALTER TABLE g SET AGGREGATION POLICY ap_3");
        engine.execute("CREATE TABLE t2 (dept VARCHAR, n NUMBER)");
        engine.execute("INSERT INTO t2 VALUES ('a',1),('b',2)");
        engine.execute("CREATE TABLE nu (dept VARCHAR, sal NUMBER)");
        engine.execute("INSERT INTO nu VALUES (NULL,1),(NULL,2),(NULL,3),('b',4),('c',5),('c',6)");
        engine.execute("ALTER TABLE nu SET AGGREGATION POLICY ap_3");
    }

    /** A query's rows, each in brackets. */
    final String rowsOf(final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final StringBuilder out = new StringBuilder();
        for (final Row row : rs.getRows()) {
            out.append(out.length() == 0 ? "[" : " [");
            for (int i = 0; i < rs.getColumns().size(); i++) {
                out.append(i == 0 ? "" : ",").append(row.getValue(i));
            }
            out.append(']');
        }
        return out.toString();
    }

    final void assertRows(final String expected, final String sql) {
        assertEquals(expected, rowsOf(sql), sql);
    }

    final void assertRefused(final String message, final String sql) {
        final RuntimeException ex = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql);
        assertEquals(message, ex.getMessage(), sql);
    }

    /** Asserts that a statement is refused for the text of the expression that would tell a value of the relation. */
    final void assertLeaks(final String text, final String sql) {
        assertRefused(PREFIX + text + " violated Aggregation Policy.", sql);
    }
}
