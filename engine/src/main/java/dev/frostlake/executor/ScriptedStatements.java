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

import dev.frostlake.metastore.Catalog;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.security.SessionSettings;
import dev.frostlake.transaction.ScriptedStep;
import dev.frostlake.transaction.TransactionManager;

/**
 * What a statement of a request that runs a block or a procedure beside other sessions' requests needs of the engine
 * (see {@code ScriptedRequest}), told from the statement as it begins:
 * <ul>
 *   <li>a block, a branch, a loop, a CALL of a SQL procedure and an EXECUTE IMMEDIATE carry statements that are
 *       judged as they begin in turn, and so do a block's own small statements - an assignment, a RETURN, a cursor's
 *       OPEN - whose expressions read as a query does;</li>
 *   <li>a query reads, without holding the engine's data where it reaches nothing but tables' rows (see
 *       {@link ParallelReadRequest});</li>
 *   <li>an INSERT, an UPDATE, a DELETE or a MERGE that reaches nothing but tables' rows computes its changes beside
 *       other sessions' statements (see {@link ParallelDmlRequest});</li>
 *   <li>a CREATE TABLE … AS SELECT whose query only reads runs it as a query, and takes the engine alone once it has
 *       its rows;</li>
 *   <li>anything else runs alone: DDL, a statement inside an open transaction, a CALL of a procedure written in
 *       another language, a statement that sets a session's variable, and whatever reaches a body that may write.</li>
 * </ul>
 */
public final class ScriptedStatements {

    private ScriptedStatements() {
    }

    /**
     * Whether a request is one statement that runs a block or a procedure, or a CREATE TABLE … AS SELECT. A text
     * that does not parse is none.
     *
     * @param sql the request's text
     * @return true for a CALL, a block, another of a block's statements sent on its own, or such a CREATE
     */
    public static boolean request(final String sql) {
        try {
            final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(sql);
            if (script.flowChain().size() != 1 || script.flowChain().get(0).statement().size() != 1) {
                return false;
            }
            final FrostlakeParser.StatementContext statement = script.flowChain().get(0).statement().get(0);
            return statement.proceduralStatement() != null || createsFromQuery(statement);
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    /**
     * What a statement needs.
     *
     * @param statement the statement
     * @param executor  the executor running it
     * @return the step
     */
    static ScriptedStep stepOf(final FrostlakeParser.StatementContext statement, final QueryExecutor executor) {
        try {
            return judged(statement, executor);
        } catch (final RuntimeException unreadable) {
            return ScriptedStep.ALONE;
        }
    }

    private static ScriptedStep judged(final FrostlakeParser.StatementContext statement,
                                       final QueryExecutor executor) {
        final FrostlakeParser.ProceduralStatementContext procedural = statement.proceduralStatement();
        if (procedural != null && carriesStatements(procedural)) {
            return ScriptedStep.CARRIES;
        }
        final TransactionManager transactions = executor.getTransactionManager();
        if (transactions.isLastingTransaction() || transactions.inAtomicSection()) {
            return ScriptedStep.ALONE;
        }
        final Catalog catalog = executor.getCatalog();
        final SessionSettings session = executor.boundSessionSettings();
        final String text = ParseTreeText.getOriginalText(statement);
        if (procedural != null) {
            if (procedural.setStatement() != null || procedural.systemCallStatement() != null
                    || procedural.asyncStatement() != null || procedural.awaitStatement() != null) {
                return ScriptedStep.ALONE;
            }
            if (ReadOnlyRequest.tokenRefusal(text, false) != null) {
                return ScriptedStep.ALONE;
            }
            if (procedural.callStatement() != null || procedural.callIntoStatement() != null) {
                return ReadOnlyBodies.namesForeignProcedure(catalog, text, session) ? ScriptedStep.ALONE
                    : ScriptedStep.CARRIES;
            }
            // A block's small statement: its expressions read as a query does.
            return ReadOnlyBodies.reachWrite(catalog, text, session) ? ScriptedStep.ALONE : ScriptedStep.CARRIES;
        }
        if (readsOnly(statement)) {
            if (ReadOnlyRequest.tokenRefusal(text) != null || ReadOnlyBodies.reachWrite(catalog, text, session)) {
                return ScriptedStep.ALONE;
            }
            return statement.queryStatement() != null && ParallelReadRequest.readsRowsOnly(text)
                && ParallelReadRequest.reachesRowsOnly(catalog, text, session, catalog.getCurrentDatabase(),
                    catalog.getCurrentSchema()) ? ScriptedStep.READS_BESIDE : ScriptedStep.READS;
        }
        if (createsFromQuery(statement) && !transactions.hasActiveTransaction()) {
            return ReadOnlyRequest.tokenRefusal(text) != null || ReadOnlyBodies.reachWrite(catalog, text, session)
                || ReadOnlyBodies.reachesStream(catalog, text, session) ? ScriptedStep.ALONE : ScriptedStep.PUBLISHES;
        }
        if (ParallelDmlRequest.candidate(statement, text) && transactions.isAutoCommit()
                && !transactions.hasActiveTransaction()
                && ParallelDmlRequest.reachesRowsOnly(catalog, text, session)) {
            return ScriptedStep.COMPUTES;
        }
        return ScriptedStep.ALONE;
    }

    /** Whether a block's statement is one that runs other statements, each judged as it begins. */
    private static boolean carriesStatements(final FrostlakeParser.ProceduralStatementContext procedural) {
        return procedural.beginEndBlock() != null || procedural.ifStatement() != null
            || procedural.caseStatement() != null || procedural.loopStatement() != null
            || procedural.whileStatement() != null || procedural.repeatStatement() != null
            || procedural.forStatement() != null || procedural.executeImmediateStatement() != null;
    }

    /** A CREATE TABLE … AS SELECT of a plain, transient or temporary table. */
    private static boolean createsFromQuery(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        final FrostlakeParser.CreateStatementContext create = ddl == null ? null : ddl.createStatement();
        return create != null && create.TABLE() != null && create.AS() != null && create.selectStatement() != null
            && create.DYNAMIC() == null && create.EVENT() == null && create.ICEBERG() == null
            && create.HYBRID() == null && create.EXTERNAL() == null && create.CLONE() == null
            && create.TEMPLATE() == null;
    }

    /** A query (SELECT / WITH, however wrapped), EXPLAIN, SHOW or DESCRIBE. */
    private static boolean readsOnly(final FrostlakeParser.StatementContext statement) {
        if (statement.queryStatement() != null || statement.explainStatement() != null) {
            return true;
        }
        final int first = statement.getStart().getType();
        return first == FrostlakeParser.SHOW || first == FrostlakeParser.DESCRIBE || first == FrostlakeParser.DESC;
    }
}
