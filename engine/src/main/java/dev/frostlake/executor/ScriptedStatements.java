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

import dev.frostlake.executor.commands.SessionOnlyCreate;
import dev.frostlake.executor.commands.SessionOnlyDrop;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.security.SessionSettings;
import dev.frostlake.transaction.ScriptedRequest;
import dev.frostlake.transaction.ScriptedStep;
import dev.frostlake.transaction.TransactionManager;

import org.antlr.v4.runtime.Token;

/**
 * What a statement of a request that runs a block or a procedure beside other sessions' requests needs of the engine
 * (see {@code ScriptedRequest}), told from the statement as it begins:
 * <ul>
 *   <li>a block, a branch, a loop, a CALL of a SQL, JavaScript or Python procedure and an EXECUTE IMMEDIATE carry
 *       statements that are judged as they begin in turn, and so do a block's own small statements - an assignment,
 *       a RETURN, a cursor's OPEN - whose expressions read as a query does;</li>
 *   <li>a query reads, without holding the engine's data where it reaches nothing but tables' rows (see
 *       {@link ParallelReadRequest});</li>
 *   <li>an INSERT, an UPDATE, a DELETE or a MERGE that reaches nothing but tables' rows computes its changes beside
 *       other sessions' statements (see {@link ParallelDmlRequest});</li>
 *   <li>a CREATE TABLE … AS SELECT whose query only reads runs it as a query, and takes the engine alone once it has
 *       its rows;</li>
 *   <li>inside an open transaction a DML statement computes the same way and leaves its changes in the transaction,
 *       a query reads as any query does, and the COMMIT or ROLLBACK of a transaction that holds nothing but rows
 *       applies or drops them holding the data alone;</li>
 *   <li>a statement that reaches a handler which may act outside the engine - a function written in another
 *       language than SQL and not declared IMMUTABLE - is computed once: a query holds the data still, a DML
 *       statement holds all of it alone, and a CREATE TABLE … AS SELECT holds its database, or the engine, from
 *       its start (see {@link ReadOnlyBodies#reachesHandler});</li>
 *   <li>anything else runs alone: DDL, a statement of an open transaction that reads a stream, a CALL of a procedure
 *       written in Java or Scala, a statement that sets a session's variable, and whatever reaches a body that
 *       may write.</li>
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
            return statement.proceduralStatement() != null || createsFromQuery(statement)
                || changesTemporaryTable(statement) || DatabaseLocalStatements.candidate(statement)
                || grantsPrivilegesToRole(statement);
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
        if (ScriptedRequest.runs() && statement.proceduralStatement() == null) {
            // Its thread holds the engine: the statement is told from the ones that carry others, and no more.
            return statement.transactionStatement() != null ? ScriptedStep.CARRIES : ScriptedStep.ALONE;
        }
        try {
            return judged(statement, executor);
        } catch (final RuntimeException unreadable) {
            return ScriptedStep.ALONE;
        }
    }

    /**
     * Whether a statement that runs alone leaves what the requests read of the catalog as it is: a query, a DML
     * statement, a BEGIN, COMMIT or ROLLBACK, or a block's SET, which stores or reads rows and changes no object,
     * and an ALTER TASK or ALTER SESSION, which changes none that is read, where nothing it reaches may change one
     * unseen (see {@link ReadOnlyBodies#keepsCatalog}). A statement a SQL body it reaches runs is judged
     * as it begins in turn. Anything else - DDL, a CALL, a system call - may change the catalog.
     *
     * @param statement the statement
     * @param executor  the executor running it
     * @return true when what was read of the catalog holds while the statement runs and after it
     */
    static boolean keepsCatalog(final FrostlakeParser.StatementContext statement, final QueryExecutor executor) {
        try {
            final FrostlakeParser.ProceduralStatementContext procedural = statement.proceduralStatement();
            if (statement.queryStatement() == null && statement.dmlStatement() == null
                    && statement.transactionStatement() == null
                    && (procedural == null || procedural.setStatement() == null)
                    && !altersTaskOrSession(statement)) {
                return false;
            }
            return ReadOnlyBodies.keepsCatalog(executor.getCatalog(), ParseTreeText.getOriginalText(statement),
                executor.boundSessionSettings());
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * An ALTER TASK or an ALTER SESSION: it changes a task or the session's own settings, neither of which is part
     * of what the requests read of the catalog - routines, views, policies, tables and streams.
     */
    private static boolean altersTaskOrSession(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        final FrostlakeParser.AlterStatementContext alter = ddl == null ? null : ddl.alterStatement();
        return alter != null && (alter.TASK() != null && alter.taskAction() != null
            || alter.SESSION() != null && alter.sessionAction() != null);
    }

    /**
     * An ALTER SESSION of parameters other than AUTOCOMMIT (see {@link SessionOnlyRequest}), on an engine that keeps
     * no write-ahead log: there the statement is logged where it ran, which takes the engine alone.
     */
    private static boolean altersSessionOnly(final FrostlakeParser.StatementContext statement, final String text,
                                             final QueryExecutor executor) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        final FrostlakeParser.AlterStatementContext alter = ddl == null ? null : ddl.alterStatement();
        return alter != null && alter.SESSION() != null && alter.sessionAction() != null
            && !executor.getEngineConfig().isWalEnabled() && SessionOnlyRequest.candidate(text);
    }

    private static ScriptedStep judged(final FrostlakeParser.StatementContext statement,
                                       final QueryExecutor executor) {
        final FrostlakeParser.ProceduralStatementContext procedural = statement.proceduralStatement();
        if (procedural != null && carriesStatements(procedural)) {
            return ScriptedStep.CARRIES;
        }
        if (procedural != null && (procedural.asyncStatement() != null || procedural.awaitStatement() != null
                || procedural.assignmentStatement() != null
                    && procedural.assignmentStatement().asyncJob() != null)) {
            // An ASYNC notes its job and runs nothing; an AWAIT runs the jobs noted, each a statement that is
            // judged as it begins.
            return ScriptedStep.CARRIES;
        }
        final TransactionManager transactions = executor.getTransactionManager();
        if (transactions.inAtomicSection()) {
            return ScriptedStep.ALONE;
        }
        if (StatementsHoldingRows.waitsReleased(statement)) {
            // Its wait gives the engine up, which a statement that shares it could not do.
            return ScriptedStep.ALONE;
        }
        // Inside an open transaction a statement that reads a stream holds it, and may wait for another session's:
        // a DML statement over a table's stream waits as it does for a table, any other runs alone.
        final boolean inTransaction = transactions.isLastingTransaction();
        final Catalog catalog = executor.getCatalog();
        final SessionSettings session = executor.boundSessionSettings();
        final String text = ParseTreeText.getOriginalText(statement);
        // Judged from what the catalog holds of the databases the statement names, none of which changes
        // meanwhile: the request shares them from here.
        DatabaseLocalStatements.readNamed(text, catalog.getCurrentDatabase());
        // A DML statement that reads a name from a variable of the running block is judged, where it may compute
        // beside others, as the text that has the name written in it (see VariableNames).
        final String written = VariableNames.written(statement, text, executor);
        final String named = written == null ? text : written;
        if (written != null) {
            DatabaseLocalStatements.readNamed(written, catalog.getCurrentDatabase());
        }
        if (inTransaction && !callsOnly(procedural, text) && ReadOnlyBodies.reachesStream(catalog, named, session)
                && !(ParallelDmlRequest.candidate(statement, named)
                    && ParallelDmlRequest.reachesRowsOnly(catalog, named, session))
                && !QueryTextCalls.reachRowsOnly(statement, text, executor)) {
            if (holdsDataOnly(statement, text, executor, false)) {
                return ScriptedStep.HOLDS_DATA;
            }
            // A table made from the stream in the session's own database is made holding that database and the
            // data alone, which is what reading the stream asks for.
            return DatabaseLocalStatements.holds(statement, text, executor) ? ScriptedStep.ALONE_IN_DATABASE
                : ScriptedStep.ALONE;
        }
        final FrostlakeParser.TransactionStatementContext ends = statement.transactionStatement();
        if (ends != null) {
            if (ends.COMMIT() == null && ends.ROLLBACK() == null) {
                // A BEGIN opens the thread's own transaction: it changes nothing another session reads, and reads
                // no row, so it holds none of the data.
                return ScriptedStep.CARRIES;
            }
            if (!transactions.hasActiveTransaction()) {
                // Nothing is open to end: the statement answers, or acknowledges a transaction that was aborted,
                // and changes nothing another session reads.
                return ScriptedStep.CARRIES;
            }
            // A transaction that holds rows alone, or on an engine that keeps no log rows and streams' records,
            // is ended holding the data.
            final Long open = transactions.getCurrentTransactionId();
            return inTransaction && (transactions.endsOverRowsOnly(open)
                    || !executor.getEngineConfig().isWalEnabled() && transactions.endsOverRowsAndStreams(open))
                ? ScriptedStep.ENDS_TRANSACTION : ScriptedStep.ALONE;
        }
        if (altersSessionOnly(statement, text, executor)) {
            // What it writes is the session's own, bound to the thread that serves it, as when it is sent on its
            // own: it shares the engine, and takes the data only where a value it is given reads rows.
            return ScriptedStep.CARRIES;
        }
        if (procedural != null) {
            if (procedural.setStatement() != null || procedural.systemCallStatement() != null) {
                return ScriptedStep.ALONE;
            }
            if (ReadOnlyRequest.tokenRefusal(text, false) != null) {
                return ScriptedStep.ALONE;
            }
            // A CALL whose answer a variable takes, v := (CALL p()), runs its procedure as a CALL does.
            final FrostlakeParser.AssignmentStatementContext assigned = procedural.assignmentStatement();
            if (procedural.callStatement() != null || procedural.callIntoStatement() != null
                    || assigned != null && assigned.callStatement() != null) {
                return ReadOnlyBodies.namesProcedureHandledAlone(catalog, text, session) ? ScriptedStep.ALONE
                    : ScriptedStep.CARRIES;
            }
            // A block's small statement: its expressions read as a query does.
            return ReadOnlyBodies.reachWrite(catalog, text, session) ? ScriptedStep.ALONE : ScriptedStep.CARRIES;
        }
        if (readsOnly(statement)) {
            if (ReadOnlyRequest.tokenRefusal(text) != null || ReadOnlyBodies.reachWrite(catalog, text, session)) {
                // A query that moves a sequence and changes nothing else holds the data alone, as a DML statement
                // that draws from the sequence does.
                return holdsDataOnly(statement, text, executor, true) ? ScriptedStep.HOLDS_DATA : ScriptedStep.ALONE;
            }
            // A query of an open transaction reads its changes over the rows as any query reads rows.
            return statement.queryStatement() != null && ParallelReadRequest.readsRowsOnly(text)
                && ParallelReadRequest.reachesRowsOnly(catalog, text, session, catalog.getCurrentDatabase(),
                    catalog.getCurrentSchema()) ? ScriptedStep.READS_BESIDE : ScriptedStep.READS;
        }
        if (changesOwnTable(statement, executor) && !transactions.hasActiveTransaction()) {
            // Nothing to read first: it shares the engine until it has resolved its table, and then takes what the
            // table asks for (see ScriptedRequest#publish).
            return ScriptedStep.PUBLISHES;
        }
        if (createsFromQuery(statement) && !transactions.hasActiveTransaction()) {
            // On an engine that logs, the statement is logged where it creates its table, so it must read there
            // too: rows read before another session's commit would not be the rows a replay reads after it.
            if (executor.getEngineConfig().isWalEnabled() || ReadOnlyRequest.tokenRefusal(text) != null
                    || ReadOnlyBodies.reachWrite(catalog, text, session)) {
                return ScriptedStep.ALONE;
            }
            if (ReadOnlyBodies.reachesHandler(catalog, text, session)) {
                // Its query calls a handler that may act outside the engine, so it is computed once: it holds what
                // it stores its table under from its start, and nothing another session does between its query's
                // end and the table's making has it run again.
                return DatabaseLocalStatements.holds(statement, text, executor) ? ScriptedStep.ALONE_IN_DATABASE
                    : ScriptedStep.ALONE;
            }
            if (ReadOnlyBodies.reachesStream(catalog, text, session)) {
                // Its query moves the stream on: a temporary table's is read holding the data alone, and any other
                // table of the session's own database holding that database too.
                if (createsTemporary(statement) && transactions.isAutoCommit()
                        && !ParallelDmlRequest.namesByVariable(text)) {
                    return ScriptedStep.PUBLISHES_HOLDING;
                }
                return DatabaseLocalStatements.holds(statement, text, executor) ? ScriptedStep.ALONE_IN_DATABASE
                    : ScriptedStep.ALONE;
            }
            return ParallelReadRequest.readsRowsOnly(text)
                && ParallelReadRequest.reachesRowsOnly(catalog, text, session, catalog.getCurrentDatabase(),
                    catalog.getCurrentSchema()) ? ScriptedStep.PUBLISHES_BESIDE : ScriptedStep.PUBLISHES;
        }
        if ((inTransaction || transactions.isAutoCommit() && !transactions.hasActiveTransaction())
                && (ParallelDmlRequest.candidate(statement, named)
                    && ParallelDmlRequest.reachesRowsOnly(catalog, named, session)
                    // A TO_QUERY call whose text is known by now reads what that text names (see QueryTextCalls).
                    || QueryTextCalls.reachRowsOnly(statement, text, executor))) {
            return inTransaction ? ScriptedStep.COMPUTES_IN_TRANSACTION : ScriptedStep.COMPUTES;
        }
        if (holdsDataOnly(statement, text, executor, false)) {
            return ScriptedStep.HOLDS_DATA;
        }
        if (DatabaseLocalStatements.holds(statement, text, executor)) {
            // A view's body, and a procedure's, is compiled as a query reads, the data held still, and its
            // database is taken alone only to store it (see CreateRelationalHandler#handleCreateView and
            // CreateRoutineHandler#handleCreateProcedure).
            return (createsView(statement) || createsProcedure(statement)) && !transactions.hasActiveTransaction()
                ? ScriptedStep.PUBLISHES : ScriptedStep.ALONE_IN_DATABASE;
        }
        if (grantsPrivilegesToRole(statement) && !executor.getEngineConfig().isWalEnabled()
                && transactions.isAutoCommit() && !transactions.hasActiveTransaction()
                && DatabaseLocalStatements.namesNoVariable(text)) {
            // What a role holds is kept in a ledger that is read and written under its own monitor: the grant
            // changes no object, and the statements that read the objects it names hold the data it holds alone.
            return ScriptedStep.HOLDS_DATA;
        }
        return ScriptedStep.ALONE;
    }

    /**
     * Whether a statement that is not computed beside others needs the data alone and no more: a DML statement of
     * an autocommit session that reads a stage, a table as it was, or a stream worked out from more than its change
     * records, and an ALTER TASK that suspends or resumes - each changes rows, a stream's place or a task's state,
     * which every other statement reads holding the data or looks at again after it computed, and no object of the
     * catalog. So does a DML statement of an open transaction that is not computed beside others: its changes stay
     * in the transaction, and where it meets another session's lock it gives the data up while it waits. Not where
     * a statement of a session that does not commit by itself would open the transaction; not on an engine that
     * logs, where the statement is logged holding the engine. Where it is asked for a query too, a query that
     * reaches a write counts as well: with nothing it reaches changing the catalog, what it writes is a sequence
     * it draws from, which every statement that draws from one moves holding the data alone.
     */
    private static boolean holdsDataOnly(final FrostlakeParser.StatementContext statement, final String text,
                                         final QueryExecutor executor, final boolean queries) {
        final TransactionManager transactions = executor.getTransactionManager();
        if (executor.getEngineConfig().isWalEnabled()) {
            return false;
        }
        if (!transactions.isLastingTransaction()
                && (transactions.hasActiveTransaction() || !transactions.isAutoCommit())) {
            return false;
        }
        // A DML statement, whether its table is written in it or named through a variable, and a query, which
        // changes nothing but a sequence it draws from.
        final boolean rows = statement.dmlStatement() != null || queries && statement.queryStatement() != null;
        if (!rows && !suspendsOrResumesTask(statement)) {
            return false;
        }
        if (ReadOnlyBodies.keepsCatalog(executor.getCatalog(), text, executor.boundSessionSettings())) {
            return true;
        }
        // The texts its own TO_QUERY calls run are looked at as each is run (see EngineDemand).
        return rows && ReadOnlyRequest.runsQueryText(text) && ReadOnlyBodies.keepsCatalogBesideQueryTexts(
            executor.getCatalog(), text, executor.boundSessionSettings());
    }

    /**
     * Whether a statement that holds the data alone, or computes beside others, calls TO_QUERY, so that the texts
     * it runs are guarded.
     *
     * @param statement the statement
     * @return true when one of the statement's words is the function's name
     */
    static boolean runsQueryText(final FrostlakeParser.StatementContext statement) {
        return statement.dmlStatement() != null
            && ReadOnlyRequest.runsQueryText(ParseTreeText.getOriginalText(statement));
    }

    /**
     * A GRANT of privileges on an object, or on all objects of a kind in a schema or a database, to a role. Not a
     * grant of OWNERSHIP, which changes the object; of a role, which changes what the sessions that hold it may
     * do everywhere; on the account or on future objects; to a user, a share, a database role or an application
     * role; nor a caller grant.
     */
    static boolean grantsPrivilegesToRole(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.SecurityStatementContext security = statement.securityStatement();
        final FrostlakeParser.GrantStatementContext grant = security == null ? null : security.grantStatement();
        if (grant == null || grant.privilegeList() == null || grant.grantCaller() != null
                || grant.ACCOUNT() != null || grant.OWNERSHIP() != null || grant.FUTURE() != null
                || grant.USER() != null || grant.SHARE() != null || grant.APPLICATION() != null
                || grant.databaseRoleGrantee() != null || grant.currentGrants() != null
                || grant.grantedUser() != null || grant.ownedPrincipal() != null
                || grant.principalName().size() != 1
                || grant.grantedObjectName() == null && grant.bulkObjectType() == null) {
            return false;
        }
        for (final FrostlakeParser.PrivilegeContext privilege : grant.privilegeList().privilege()) {
            if ("OWNERSHIP".equalsIgnoreCase(privilege.getStart().getText())) {
                return false;
            }
        }
        return true;
    }

    /**
     * A CALL, or a variable that takes a CALL's answer, with no query of its own among its arguments: it reads
     * nothing itself, and the statements its procedure runs are judged one by one.
     */
    private static boolean callsOnly(final FrostlakeParser.ProceduralStatementContext procedural,
                                     final String text) {
        if (procedural == null) {
            return false;
        }
        final FrostlakeParser.AssignmentStatementContext assigned = procedural.assignmentStatement();
        if (procedural.callStatement() == null && procedural.callIntoStatement() == null
                && (assigned == null || assigned.callStatement() == null)) {
            return false;
        }
        for (final Token token : ReadOnlyRequest.tokens(text)) {
            if (token.getType() == FrostlakeLexer.SELECT || token.getType() == FrostlakeLexer.WITH
                    || token.getType() == FrostlakeLexer.TABLE) {
                return false;
            }
        }
        return true;
    }

    /** An ALTER TASK ... SUSPEND or ... RESUME. */
    static boolean suspendsOrResumesTask(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        final FrostlakeParser.AlterStatementContext alter = ddl == null ? null : ddl.alterStatement();
        return alter != null && alter.TASK() != null && alter.taskAction() != null
            && (alter.taskAction().SUSPEND() != null || alter.taskAction().RESUME() != null);
    }

    /**
     * Whether a statement that runs alone may change what no log record of its own can carry: a block's own
     * statement, which is no statement outside its block, or a query that reaches a write. A transaction's BEGIN,
     * COMMIT or ROLLBACK and a query that only reads change nothing a record would hold.
     *
     * @param statement the statement
     * @param executor  the executor running it
     * @return true when the statement's work needs a checkpoint to survive a restart
     */
    static boolean changesWhatNoRecordCarries(final FrostlakeParser.StatementContext statement,
                                              final QueryExecutor executor) {
        if (statement.transactionStatement() != null) {
            return false;
        }
        if (statement.proceduralStatement() != null) {
            return true;
        }
        if (!readsOnly(statement)) {
            return false;
        }
        final String text = ParseTreeText.getOriginalText(statement);
        try {
            // A sequence it draws from is marked in the log where it stands (see CounterMark).
            return ReadOnlyRequest.actsUnrecorded(text)
                || ReadOnlyBodies.reachWrite(executor.getCatalog(), text, executor.boundSessionSettings());
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /** Whether a block's statement is one that runs other statements, each judged as it begins. */
    private static boolean carriesStatements(final FrostlakeParser.ProceduralStatementContext procedural) {
        return procedural.beginEndBlock() != null || procedural.ifStatement() != null
            || procedural.caseStatement() != null || procedural.loopStatement() != null
            || procedural.whileStatement() != null || procedural.repeatStatement() != null
            || procedural.forStatement() != null || procedural.executeImmediateStatement() != null;
    }

    /** A CREATE TEMPORARY TABLE of plain columns, or a DROP TABLE: what may change a session's own table alone. */
    private static boolean changesTemporaryTable(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        if (ddl == null) {
            return false;
        }
        if (ddl.createStatement() != null) {
            return SessionOnlyCreate.plain(ddl.createStatement());
        }
        final FrostlakeParser.DropStatementContext drop = ddl.dropStatement();
        return drop != null && drop.TABLE() != null && drop.ICEBERG() == null && drop.EVENT() == null
            && drop.DYNAMIC() == null;
    }

    /** {@link #changesTemporaryTable} where a DROP names, as the statement begins, a table of the session's own. */
    private static boolean changesOwnTable(final FrostlakeParser.StatementContext statement,
                                           final QueryExecutor executor) {
        if (!changesTemporaryTable(statement)) {
            return false;
        }
        final FrostlakeParser.DropStatementContext drop = statement.ddlStatement().dropStatement();
        return drop == null || SessionOnlyDrop.named(drop, executor);
    }

    /** A CREATE TABLE … AS SELECT of a plain, transient or temporary table. */
    private static boolean createsFromQuery(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        final FrostlakeParser.CreateStatementContext create = ddl == null ? null : ddl.createStatement();
        return create != null && create.TABLE() != null && create.AS() != null && create.selectStatement() != null
            && create.DYNAMIC() == null && create.EVENT() == null && create.ICEBERG() == null
            && create.HYBRID() == null && create.EXTERNAL() == null && create.CLONE() == null
            && create.TEMPLATE() == null && create.INTERACTIVE() == null;
    }

    /** A CREATE VIEW of a plain view: not a materialized nor a semantic one. */
    private static boolean createsView(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        final FrostlakeParser.CreateStatementContext create = ddl == null ? null : ddl.createStatement();
        return create != null && DatabaseLocalStatements.objectWord(create) == FrostlakeParser.VIEW
            && create.selectStatement() != null && create.MATERIALIZED() == null && create.SEMANTIC() == null;
    }

    /** A CREATE PROCEDURE that writes its body out. */
    private static boolean createsProcedure(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        final FrostlakeParser.CreateStatementContext create = ddl == null ? null : ddl.createStatement();
        return create != null && DatabaseLocalStatements.objectWord(create) == FrostlakeParser.PROCEDURE
            && create.PROCEDURE() != null && create.bodyDefinition() != null;
    }

    /** Whether a CREATE TABLE is written TEMPORARY, TEMP or VOLATILE. */
    private static boolean createsTemporary(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.CreateStatementContext create = statement.ddlStatement().createStatement();
        return create.TEMPORARY() != null || create.TEMP() != null || create.VOLATILE() != null;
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
