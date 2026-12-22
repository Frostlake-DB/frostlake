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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A session's own temporary table that takes the name of a stream's table neither drops nor replaces that table: the
 * session reads the stream's changes, consumes them and asks SYSTEM$STREAM_HAS_DATA of the stream as any other session
 * does. A view stream read in that session is refused while the temporary table tracks no changes, as the view reads
 * the temporary table there, and lists the temporary table's changes since its offset once it tracks them
 * (live-verified); a table stream is read as it is anywhere, where the account fails the read with an internal error.
 */
public class StreamSessionTemporaryShadowTest {

    private ConcurrentDatabaseEngine concurrent;
    private SessionContext session;

    @BeforeEach
    public void openSession() {
        concurrent = new ConcurrentDatabaseEngine();
        session = concurrent.createSession();
        perform("CREATE DATABASE sts");
        perform("USE SCHEMA sts.public");
    }

    @AfterEach
    public void closeSession() {
        concurrent.shutdown();
    }

    /** Runs a statement in the session: its rows as {@code a|b ;; c|d}, or {@code REFUSED} and the refusal. */
    private String say(final String sql) {
        try {
            final ResultSet rows = concurrent.executeQuery(sql, session);
            final StringBuilder out = new StringBuilder();
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** Runs a statement a later one stands on, which must not be refused. */
    private void perform(final String sql) {
        final String answered = say(sql);
        assertFalse(answered.startsWith("REFUSED"), sql + " => " + answered);
    }

    @Test
    public void aTableStreamIsReadBesideTheSessionsTemporaryTable() {
        perform("CREATE TABLE t (id INT, v STRING)");
        perform("CREATE STREAM st ON TABLE t");
        perform("INSERT INTO t VALUES (2, 'perm2')");
        perform("CREATE TEMPORARY TABLE t (id INT, v STRING)");
        perform("INSERT INTO t VALUES (3, 'temp3')");
        assertEquals("2|INSERT", say("SELECT id, METADATA$ACTION FROM st"));
        assertEquals("true", say("SELECT SYSTEM$STREAM_HAS_DATA('st')"));
        perform("CREATE TABLE u (id INT)");
        assertEquals("1", say("INSERT INTO u SELECT id FROM st"));
        assertEquals("0", say("SELECT COUNT(*) FROM st"));
        perform("DROP TABLE t");
        perform("INSERT INTO t VALUES (4, 'perm4')");
        assertEquals("4|INSERT", say("SELECT id, METADATA$ACTION FROM st"));
        assertEquals("2", say("SELECT id FROM u"));
    }

    @Test
    public void aViewStreamReadThroughTheSessionsUntrackedTemporaryTableIsRefused() {
        perform("CREATE TABLE tv (id INT, v STRING)");
        perform("CREATE VIEW vtv AS SELECT id, v FROM tv");
        perform("CREATE STREAM svt ON VIEW vtv");
        perform("INSERT INTO tv VALUES (2, 'perm2')");
        perform("CREATE TEMPORARY TABLE tv (id INT, v STRING)");
        assertEquals("REFUSED SQL compilation error: Change tracking is not enabled or has been missing for the time"
            + " range requested on table 'STS.PUBLIC.TV'.", say("SELECT id, METADATA$ACTION FROM svt"));
        assertEquals("true", say("SELECT SYSTEM$STREAM_HAS_DATA('svt')"));
        perform("DROP TABLE tv");
        assertEquals("2|INSERT", say("SELECT id, METADATA$ACTION FROM svt"));
    }

    @Test
    public void aViewStreamReadsTheChangesOfTheSessionsTrackedTemporaryTable() {
        perform("CREATE TABLE tw (id INT)");
        perform("CREATE VIEW vtw AS SELECT id FROM tw");
        perform("CREATE STREAM svw ON VIEW vtw");
        perform("INSERT INTO tw VALUES (1)");
        perform("CREATE TABLE tw2 (id INT)");
        perform("CREATE TEMPORARY TABLE tw (id INT)");
        perform("ALTER TABLE tw SET CHANGE_TRACKING = TRUE");
        perform("INSERT INTO tw VALUES (2)");
        assertEquals("2|INSERT", say("SELECT id, METADATA$ACTION FROM svw ORDER BY 1"));
        assertEquals("true", say("SELECT SYSTEM$STREAM_HAS_DATA('svw')"));
        assertEquals("1", say("INSERT INTO tw2 SELECT id FROM svw"));
        perform("DROP TABLE tw");
        // The consuming read moved the offset past the permanent table's change too.
        assertEquals("", say("SELECT id, METADATA$ACTION FROM svw ORDER BY 1"));
        assertEquals("2", say("SELECT id FROM tw2 ORDER BY 1"));
    }

    @Test
    public void aJoinViewStreamReadsTheChangesOfTheSessionsTrackedTemporaryTable() {
        perform("CREATE TABLE tjw (id INT)");
        perform("CREATE TABLE tjv (id INT, v STRING)");
        perform("INSERT INTO tjv VALUES (1, 'one'), (2, 'two')");
        perform("CREATE VIEW vjw AS SELECT tjw.id, tjv.v FROM tjw JOIN tjv ON tjw.id = tjv.id");
        perform("CREATE STREAM sjw ON VIEW vjw");
        // The permanent table took no change: the temporary table's are the stream's all the same.
        perform("CREATE TEMPORARY TABLE tjw (id INT)");
        perform("ALTER TABLE tjw SET CHANGE_TRACKING = TRUE");
        perform("INSERT INTO tjw VALUES (2)");
        assertEquals("2|two|INSERT", say("SELECT id, v, METADATA$ACTION FROM sjw ORDER BY 1"));
        perform("CREATE TABLE tjo (id INT)");
        assertEquals("1", say("INSERT INTO tjo SELECT id FROM sjw"));
        assertEquals("", say("SELECT id, v, METADATA$ACTION FROM sjw ORDER BY 1"));
    }
}
