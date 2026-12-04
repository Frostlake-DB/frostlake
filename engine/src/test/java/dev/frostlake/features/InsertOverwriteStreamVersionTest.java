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

package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An INSERT OVERWRITE writes a stream version whose DML_MODE is INSERT_OVERWRITE, whatever it removed and added -
 * into a table holding rows or an empty one, with rows or none, inside a transaction too, and for each target of a
 * multi-table INSERT OVERWRITE - and whose estimate is the rows it added less those it removed, for an append-only
 * stream as well. SYSTEM$STREAM_HAS_DATA counts it where it added rows, or, for a standard stream, removed some.
 */
public class InsertOverwriteStreamVersionTest extends BaseDatabaseTest {

    private static final String BACKLOG = "SELECT DML_MODE, ROWS_ADDED, ROWS_REMOVED, ESTIMATED_ROWS_TO_PROCESS"
        + " FROM TABLE(SYSTEM$STREAM_BACKLOG('%s')) ORDER BY STREAM_OFFSET_TIME";

    private String backlog(final String stream) {
        final ResultSet rs = engine.executeQuery(String.format(BACKLOG, stream));
        final StringBuilder text = new StringBuilder();
        for (final Row row : rs.getRows()) {
            if (text.length() > 0) {
                text.append(" ; ");
            }
            for (int i = 0; i < row.getValues().size(); i++) {
                text.append(i > 0 ? "|" : "").append(row.getValue(i));
            }
        }
        return text.toString();
    }

    private String hasData(final String standard, final String appendOnly) {
        final Row row = engine.executeQuery("SELECT SYSTEM$STREAM_HAS_DATA('" + standard + "'), SYSTEM$STREAM_HAS_DATA('"
            + appendOnly + "')").getRows().get(0);
        return row.getValue(0) + "|" + row.getValue(1);
    }

    @Test
    public void everyOverwriteIsAnInsertOverwriteVersion() {
        engine.execute("CREATE TABLE ot1 (a INT)");
        engine.execute("INSERT INTO ot1 VALUES (1), (2), (3)");
        engine.execute("CREATE STREAM os1 ON TABLE ot1");
        engine.execute("CREATE STREAM os1a ON TABLE ot1 APPEND_ONLY = TRUE");
        engine.execute("INSERT OVERWRITE INTO ot1 VALUES (7), (8)");
        assertEquals("INSERT_OVERWRITE|2|3|-1", backlog("os1"));
        assertEquals("INSERT_OVERWRITE|2|3|-1", backlog("os1a"));
        engine.execute("INSERT OVERWRITE INTO ot1 SELECT 1 WHERE 1 = 0");
        engine.execute("INSERT OVERWRITE INTO ot1 SELECT 1 WHERE 1 = 0");
        engine.execute("INSERT OVERWRITE INTO ot1 VALUES (5)");
        final String versions = "INSERT_OVERWRITE|2|3|-1 ; INSERT_OVERWRITE|0|2|-2 ; INSERT_OVERWRITE|0|0|0"
            + " ; INSERT_OVERWRITE|1|0|1";
        assertEquals(versions, backlog("os1"));
        assertEquals(versions, backlog("os1a"));
    }

    @Test
    public void anOverwriteOfTheSameRowsEstimatesNone() {
        engine.execute("CREATE TABLE h1 (a INT)");
        engine.execute("INSERT INTO h1 VALUES (1), (2)");
        engine.execute("CREATE STREAM hs1 ON TABLE h1");
        engine.execute("CREATE STREAM hs1a ON TABLE h1 APPEND_ONLY = TRUE");
        engine.execute("INSERT OVERWRITE INTO h1 SELECT a FROM h1");
        assertEquals("INSERT_OVERWRITE|2|2|0", backlog("hs1a"));
        assertEquals("true|true", hasData("hs1", "hs1a"));
    }

    @Test
    public void streamHasDataFollowsTheRowsTheOverwriteMoved() {
        engine.execute("CREATE TABLE e1 (a INT)");
        engine.execute("CREATE STREAM es1 ON TABLE e1");
        engine.execute("CREATE STREAM es1a ON TABLE e1 APPEND_ONLY = TRUE");
        engine.execute("INSERT OVERWRITE INTO e1 SELECT 1 WHERE 1 = 0");
        assertEquals("false|false", hasData("es1", "es1a"));
        engine.execute("CREATE TABLE f1 (a INT)");
        engine.execute("INSERT INTO f1 VALUES (1), (2)");
        engine.execute("CREATE STREAM fs1 ON TABLE f1");
        engine.execute("CREATE STREAM fs1a ON TABLE f1 APPEND_ONLY = TRUE");
        engine.execute("INSERT OVERWRITE INTO f1 SELECT 1 WHERE 1 = 0");
        assertEquals("true|false", hasData("fs1", "fs1a"));
        engine.execute("CREATE TABLE g1 (a INT)");
        engine.execute("CREATE STREAM gs1 ON TABLE g1");
        engine.execute("CREATE STREAM gs1a ON TABLE g1 APPEND_ONLY = TRUE");
        engine.execute("INSERT OVERWRITE INTO g1 VALUES (1)");
        assertEquals("true|true", hasData("gs1", "gs1a"));
    }

    @Test
    public void aMultiTableOverwriteWritesOneForEachTarget() {
        engine.execute("CREATE TABLE ot2 (a INT)");
        engine.execute("CREATE TABLE ot3 (a INT)");
        engine.execute("INSERT INTO ot2 VALUES (1), (2)");
        engine.execute("CREATE STREAM os2 ON TABLE ot2");
        engine.execute("CREATE STREAM os3 ON TABLE ot3");
        engine.execute("INSERT OVERWRITE ALL INTO ot2 INTO ot3 SELECT 9");
        assertEquals("INSERT_OVERWRITE|1|2|-1", backlog("os2"));
        assertEquals("INSERT_OVERWRITE|1|0|1", backlog("os3"));
        engine.execute("CREATE TABLE k1 (a INT)");
        engine.execute("INSERT INTO k1 VALUES (1), (2)");
        engine.execute("CREATE STREAM ks1 ON TABLE k1");
        engine.execute("INSERT OVERWRITE ALL INTO k1 SELECT 1 WHERE 1 = 0");
        assertEquals("INSERT_OVERWRITE|0|2|-2", backlog("ks1"));
    }

    @Test
    public void anOverwriteInsideATransactionWritesItsVersionToo() {
        engine.execute("CREATE TABLE i1 (a INT)");
        engine.execute("CREATE STREAM is1 ON TABLE i1");
        engine.execute("BEGIN");
        engine.execute("INSERT OVERWRITE INTO i1 SELECT 1 WHERE 1 = 0");
        engine.execute("COMMIT");
        assertEquals("INSERT_OVERWRITE|0|0|0", backlog("is1"));
        engine.execute("CREATE TABLE j1 (a INT)");
        engine.execute("INSERT INTO j1 VALUES (1), (2)");
        engine.execute("CREATE STREAM js1 ON TABLE j1");
        engine.execute("BEGIN");
        engine.execute("INSERT OVERWRITE INTO j1 SELECT 1 WHERE 1 = 0");
        engine.execute("INSERT OVERWRITE INTO j1 VALUES (5)");
        engine.execute("COMMIT");
        assertEquals("INSERT_OVERWRITE|0|2|-2 ; INSERT_OVERWRITE|1|0|1", backlog("js1"));
    }
}
