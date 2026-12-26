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
package dev.frostlake.transaction;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A procedure's own transaction, begun beside its caller's open one, meets the caller's locks: an update of a table the
 * caller's transaction wrote is refused as a deadlock, as nothing could let the lock go, rather than lost.
 */
public class NestedTransactionLockTest {

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    @BeforeEach
    public void setUp() {
        engine = new ConcurrentDatabaseEngine();
        session = engine.createSession();
        run("CREATE DATABASE d");
        run("USE d.PUBLIC");
        run("CREATE PROCEDURE p() RETURNS VARCHAR AS BEGIN BEGIN TRANSACTION; "
            + "UPDATE t SET v = v + 10 WHERE id = 1; COMMIT; RETURN 'updated'; "
            + "EXCEPTION WHEN OTHER THEN ROLLBACK; RETURN SQLERRM; END");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        engine.execute(sql, session);
    }

    private String value(final String sql) {
        return String.valueOf(engine.executeQuery(sql, session).getRows().get(0).getValue(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TABLE", "TEMPORARY TABLE"})
    public void anUpdateOfATableTheCallerWroteIsRefused(final String kind) {
        run("CREATE " + kind + " t (id INT, v INT)");
        run("INSERT INTO t VALUES (1, 0)");
        run("BEGIN");
        run("UPDATE t SET v = v + 1 WHERE id = 1");
        final String refused = value("CALL p()");
        assertTrue(refused.contains("a deadlock with this lock was detected"), refused);
        run("COMMIT");
        assertEquals("1", value("SELECT v FROM t"));
    }

    @Test
    public void anotherTableIsFree() {
        run("CREATE TABLE t (id INT, v INT)");
        run("INSERT INTO t VALUES (1, 0)");
        run("CREATE TABLE other (v INT)");
        run("BEGIN");
        run("INSERT INTO other VALUES (1)");
        assertEquals("updated", value("CALL p()"));
        run("ROLLBACK");
        assertEquals("10", value("SELECT v FROM t"));
        assertEquals("0", value("SELECT COUNT(*) FROM other"));
    }
}
