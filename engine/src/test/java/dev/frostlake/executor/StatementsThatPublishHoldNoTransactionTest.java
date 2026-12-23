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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.transaction.ScriptedStep;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement of a request that runs beside other sessions' may read first and take what it stores under only once
 * it has its rows - a CREATE TABLE … AS SELECT, a CREATE VIEW, a CREATE PROCEDURE, a DROP of a session's own
 * table - letting go of what it shared in between, where another session's statement may run. It is judged to do so
 * only where its session has no transaction open: inside one it takes what it needs as it begins. So no transaction
 * of the session is open in that moment for another session's SYSTEM$ABORT_TRANSACTION to end - the statement's own
 * is not one that function ends - and a statement never goes on past such a moment inside a transaction that was
 * aborted in it.
 */
public class StatementsThatPublishHoldNoTransactionTest {

    /** The steps of a statement that takes what it stores under in the middle of its run. */
    private static final Set<ScriptedStep> PUBLISHING = EnumSet.of(ScriptedStep.PUBLISHES,
        ScriptedStep.PUBLISHES_BESIDE, ScriptedStep.PUBLISHES_HOLDING);

    private static final String[] STATEMENTS = {
        "CREATE TABLE made AS SELECT k FROM t",
        "CREATE OR REPLACE TABLE made AS SELECT k FROM t",
        "CREATE TABLE IF NOT EXISTS t AS SELECT 1 AS k",
        "CREATE TEMPORARY TABLE made_own AS SELECT k FROM t",
        "CREATE TEMPORARY TABLE made_from_stream AS SELECT k FROM s",
        "CREATE TEMPORARY TABLE made_plain (k INT)",
        "DROP TABLE own",
        "CREATE VIEW made_view AS SELECT k FROM t",
        "CREATE PROCEDURE made_procedure() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'",
    };

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE pb");
        engine.execute("USE pb.PUBLIC");
        engine.execute("CREATE TABLE t (k INT)");
        engine.execute("CREATE STREAM s ON TABLE t");
        engine.execute("CREATE TEMPORARY TABLE own (k INT)");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private ScriptedStep stepOf(final String sql) {
        final FrostlakeParser.StatementContext statement =
            QueryExecutor.parsedScriptQuietly(sql).flowChain(0).statement(0);
        return ScriptedStatements.stepOf(statement, engine.getExecutor());
    }

    private int publishing() {
        int publishing = 0;
        for (final String sql : STATEMENTS) {
            if (PUBLISHING.contains(stepOf(sql))) {
                publishing++;
            }
        }
        return publishing;
    }

    @Test
    public void aStatementPublishesOnlyWhereItsSessionHasNoTransactionOpen() {
        final int outside = publishing();
        assertTrue(outside >= 6, "most of the statements read first and take what they store under afterwards: "
            + outside);
        assertTrue(engine.execute("BEGIN TRANSACTION").isSuccess());
        assertTrue(engine.execute("INSERT INTO t VALUES (1)").isSuccess());
        assertTrue(engine.getExecutor().getTransactionManager().isLastingTransaction());
        for (final String sql : STATEMENTS) {
            assertFalse(PUBLISHING.contains(stepOf(sql)), sql + " is judged " + stepOf(sql));
        }
        assertTrue(engine.execute("ROLLBACK").isSuccess());
        assertEquals(outside, publishing());
    }
}
