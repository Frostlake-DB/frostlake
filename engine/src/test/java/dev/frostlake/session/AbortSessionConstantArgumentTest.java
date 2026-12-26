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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * SYSTEM$ABORT_SESSION names its session as the statement compiles: an argument that reads a row is refused and ends no
 * session (live-verified for a column), where a literal, a session variable, a query that reads no table and a block's
 * variable name one. Engine only: the function is not run on the live account.
 */
public class AbortSessionConstantArgumentTest {

    private static final String REFUSED = "REFUSED SQL compilation error:\nargument 0 to function "
        + "SqlIdentifier{qualifierNames=[], identifierName=SYSTEM$ABORT_SESSION} needs to be constant, found '";

    private ConcurrentDatabaseEngine engine;
    private SessionContext named;
    private SessionContext other;
    private String number;

    @BeforeEach
    public void setUp() {
        engine = new ConcurrentDatabaseEngine();
        named = engine.createSession();
        other = engine.createSession();
        say(other, "CREATE DATABASE d");
        number = say(named, "SELECT CURRENT_SESSION()");
        say(other, "CREATE TABLE d.PUBLIC.t (g INT, s VARCHAR)");
        say(other, "INSERT INTO d.PUBLIC.t VALUES (" + number + ", '" + number + "')");
        say(other, "USE SCHEMA d.PUBLIC");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private String say(final SessionContext session, final String sql) {
        try {
            final StringBuilder out = new StringBuilder();
            for (final Row row : engine.executeQuery(sql, session).getRows()) {
                out.append(out.length() == 0 ? "" : ";").append(row.getValue(0));
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    @Test
    public void anArgumentThatReadsARowEndsNoSession() {
        final String[][] cells = {
            {"SELECT SYSTEM$ABORT_SESSION(g) FROM t", "T.G"},
            {"SELECT SYSTEM$ABORT_SESSION(g) FROM t WHERE FALSE", "T.G"},
            {"SELECT 1 FROM t WHERE SYSTEM$ABORT_SESSION(g) = 'x'", "T.G"},
            {"SELECT SYSTEM$ABORT_SESSION(s) FROM t", "T.S"},
            {"SELECT SYSTEM$ABORT_SESSION((SELECT g FROM t))", "(SELECT T.G AS \"G\" FROM T AS T)"},
        };
        for (final String[] cell : cells) {
            assertEquals(REFUSED + cell[1] + "'", say(other, cell[0]), cell[0]);
        }
        assertEquals("1", say(named, "SELECT 1"));
    }

    @Test
    public void aConstantNamesTheSession() {
        // A number no session has: the answer is the same and nothing ends.
        final String ended = "session [77] terminated.";
        assertEquals(ended, say(other, "SELECT SYSTEM$ABORT_SESSION(77)"));
        assertEquals(ended, say(other, "SELECT SYSTEM$ABORT_SESSION('77') FROM t"));
        assertEquals(ended, say(other, "SELECT SYSTEM$ABORT_SESSION((SELECT 77))"));
        say(other, "SET sid = 77");
        assertEquals(ended, say(other, "SELECT SYSTEM$ABORT_SESSION($sid)"));
        assertEquals(ended, say(other, "EXECUTE IMMEDIATE 'DECLARE s INT DEFAULT 77; r VARCHAR; BEGIN "
            + "r := SYSTEM$ABORT_SESSION(s); RETURN r; END'"));
        assertEquals("session [" + number + "] terminated.", say(other, "SELECT SYSTEM$ABORT_SESSION(" + number + ")"));
    }
}
