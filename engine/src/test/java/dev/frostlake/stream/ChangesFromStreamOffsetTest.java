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

package dev.frostlake.stream;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * CHANGES … AT (STREAM => 's') starts at the stream's offset and reads the relation's changes from there: up to the
 * clause's END where it has one, and all of them for INFORMATION => DEFAULT, whatever kind of changes the stream
 * itself records.
 */
public class ChangesFromStreamOffsetTest extends MeasuredCellsTestSupport {

    private static final String ALL = "1|1|DELETE|false ;; 2|2|DELETE|true ;; 2|20|INSERT|true ;; 3|3|INSERT|false";
    private static final String UP_TO_UPDATE = "2|2|DELETE|true ;; 2|20|INSERT|true ;; 3|3|INSERT|false";
    private static final String UP_TO_INSERT = "3|3|INSERT|false";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t (a INT, b INT)");
        engine.execute("CREATE TABLE t2 (a INT, b INT) CHANGE_TRACKING = TRUE");
        engine.execute("INSERT INTO t VALUES (1, 1), (2, 2)");
        engine.execute("CREATE VIEW v CHANGE_TRACKING = TRUE AS SELECT a, b FROM t WHERE a < 100");
        engine.execute("CREATE VIEW u CHANGE_TRACKING = TRUE AS SELECT a, b FROM t UNION ALL SELECT a, b FROM t2");
        engine.execute("CREATE STREAM every ON TABLE t");
        engine.execute("CREATE STREAM appends ON TABLE t APPEND_ONLY = TRUE");
        engine.execute("CREATE STREAM of_view ON VIEW v");
        engine.execute("CREATE STREAM of_union ON VIEW u");
        engine.execute("CREATE STREAM of_other ON TABLE t2");
        engine.execute("INSERT INTO t VALUES (3, 3)");
        engine.execute("SET inserted = LAST_QUERY_ID()");
        engine.execute("UPDATE t SET b = 20 WHERE a = 2");
        engine.execute("SET updated = LAST_QUERY_ID()");
        engine.execute("DELETE FROM t WHERE a = 1");
        engine.execute("INSERT INTO t2 VALUES (9, 9)");
    }

    private static String changes(final String relation, final String information, final String stream,
                                  final String end) {
        return "SELECT a, b, METADATA$ACTION, METADATA$ISUPDATE FROM " + relation + " CHANGES(INFORMATION => "
            + information + ") AT(STREAM => '" + stream + "')" + end + " ORDER BY 1, 2";
    }

    @Test
    public void theEndIsTheLastChangeRead() {
        for (final String[] read : new String[][] {{"t", "every"}, {"v", "of_view"}, {"v", "every"}, {"t", "of_view"},
            {"u", "of_union"}, {"t", "appends"}, {"v", "appends"}}) {
            assertAnswer(UP_TO_INSERT, changes(read[0], "DEFAULT", read[1], " END(STATEMENT => $inserted)"));
            assertAnswer(UP_TO_UPDATE, changes(read[0], "DEFAULT", read[1], " END(STATEMENT => $updated)"));
            assertAnswer(UP_TO_INSERT, changes(read[0], "APPEND_ONLY", read[1], " END(STATEMENT => $updated)"));
        }
        assertAnswer(ALL, changes("t", "DEFAULT", "every", " END(OFFSET => 0)"));
    }

    @Test
    public void everyChangeIsReadFromAnAppendOnlyStreamsOffset() {
        assertAnswer(ALL, changes("t", "DEFAULT", "every", ""));
        assertAnswer(ALL, changes("t", "DEFAULT", "appends", ""));
        assertAnswer(ALL, changes("v", "DEFAULT", "appends", ""));
        assertAnswer(UP_TO_INSERT, changes("t", "APPEND_ONLY", "appends", ""));
        // The rows keep the identities a standard stream gives them.
        assertAnswer("3|8", "SELECT COUNT(DISTINCT METADATA$ROW_ID), COUNT(*) FROM (SELECT * FROM t CHANGES(INFORMATION "
            + "=> DEFAULT) AT(STREAM => 'every') UNION ALL SELECT * FROM t CHANGES(INFORMATION => DEFAULT) AT(STREAM => "
            + "'appends'))");
    }

    @Test
    public void theStreamsOffsetIsLeftAndFollowed() {
        assertAnswer(ALL, changes("t", "DEFAULT", "appends", ""));
        engine.execute("CREATE TABLE sink AS SELECT a, b FROM appends");
        assertAnswer("3|3", "SELECT * FROM sink");
        assertAnswer("", changes("t", "DEFAULT", "appends", ""));
        engine.execute("UPDATE t SET b = 30 WHERE a = 3");
        assertAnswer("3|3|DELETE|true ;; 3|30|INSERT|true", changes("t", "DEFAULT", "appends", ""));
    }

    /** A transaction reads the changes made before it began, from either stream. */
    @Test
    public void aTransactionReadsUpToWhereItBegan() {
        engine.execute("BEGIN");
        engine.execute("INSERT INTO t VALUES (50, 50)");
        assertAnswer(ALL, changes("t", "DEFAULT", "every", ""));
        assertAnswer(ALL, changes("t", "DEFAULT", "appends", ""));
        engine.execute("ROLLBACK");
        assertAnswer(ALL, changes("t", "DEFAULT", "appends", ""));
    }

    @Test
    public void aStreamOfAnotherTableGivesNothing() {
        assertAnswer("", changes("t", "DEFAULT", "of_other", ""));
        assertAnswer("", changes("t", "DEFAULT", "of_other", " END(STATEMENT => $updated)"));
    }

    /** The offset of a stream cloned with its table is the clone's beginning, as the cloned stream's own reads have it. */
    @Test
    public void aClonedStreamStartsAtTheClone() {
        engine.execute("CREATE SCHEMA copied CLONE test_schema");
        assertEngineAnswer("", changes("copied.t", "DEFAULT", "copied.appends", ""));
        assertEngineAnswer("", changes("copied.t", "DEFAULT", "copied.every", " END(OFFSET => 0)"));
        engine.execute("UPDATE copied.t SET b = 30 WHERE a = 3");
        assertEngineAnswer("3|3|DELETE|true ;; 3|30|INSERT|true",
            changes("copied.t", "DEFAULT", "copied.appends", ""));
        assertAnswer(ALL, changes("test_schema.t", "DEFAULT", "test_schema.appends", ""));
    }

    @Test
    public void anOffsetBeforeTheTableIsRefused() {
        engine.execute("CREATE OR REPLACE TABLE t (a INT, b INT) CHANGE_TRACKING = TRUE");
        engine.execute("INSERT INTO t VALUES (7, 7)");
        assertEngineAnswer("REFUSED Time travel data is not available for table T. The requested time is either beyond the "
            + "allowed time travel period or before the object creation time.",
            changes("t", "DEFAULT", "every", " END(OFFSET => 0)"));
    }
}
