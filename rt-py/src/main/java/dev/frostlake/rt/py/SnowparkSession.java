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

package dev.frostlake.rt.py;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.LentScope;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.executor.commands.FailureCode;
import dev.frostlake.executor.udf.HandlerCall;
import dev.frostlake.executor.udf.TemporaryObjectStatements;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import dev.frostlake.transaction.ScriptedRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class SnowparkSession {
    private final DatabaseEngine engine;
    private final boolean ownersRights;
    /**
     * The thread the session was made on, the one running the procedure's statement: a statement another thread
     * sends, a {@code threading.Thread} the handler hands the session to and joins, runs under what that statement
     * holds (see {@link DatabaseEngine#beginLentStatement}).
     */
    private final Thread owner;

    /**
     * The request the session's thread runs beside other sessions' requests, or null: a statement another thread
     * sends takes nothing of the engine for itself, so it runs only while that request holds the engine alone.
     */
    private final ScriptedRequest ownerRequest;

    /** What the owner had bound of its session when it last ran a statement: a lent statement runs in it. */
    private volatile LentScope lentScope;

    /**
     * The run of the handler the session was made for, or null for a session made outside one: a statement another
     * thread sends is taken only while that handler runs.
     */
    private final HandlerCall call;

    public SnowparkSession(final DatabaseEngine engine) {
        this(engine, false);
    }

    public SnowparkSession(final DatabaseEngine engine, final boolean ownersRights) {
        this.engine = engine;
        this.ownersRights = ownersRights;
        this.owner = Thread.currentThread();
        this.ownerRequest = ScriptedRequest.bound();
        this.call = HandlerCall.current();
        this.lentScope = engine.lendableScope();
    }

    public PythonResultSet sql(final String sqlText) {
        rejectTemporaryObjectUnderOwnersRights(sqlText);
        try {
            // General execute, not executeQuery: handler code runs DDL and DML (CREATE OR REPLACE
            // TABLE, TRUNCATE, MERGE, DELETE, ...) through session.sql exactly as it does queries.
            final ExecutionResult result = run(sqlText);
            if (!result.isSuccess()) {
                throw new RuntimeException(result.getErrorMessage());
            }
            final List<ResultSet> resultSets = result.getResultSets();
            final ResultSet rs = resultSets == null || resultSets.isEmpty()
                ? new ResultSet(new ArrayList<>(), new ArrayList<>())
                : resultSets.get(resultSets.size() - 1);
            return new PythonResultSet(rs);
        } catch (final Exception e) {
            throw new RuntimeException("Error executing SQL: " + e.getMessage(), e);
        }
    }

    /**
     * Runs one statement: on the procedure's own thread as any statement it sends, on another thread inside a lent
     * statement, since the procedure's statement holds the engine while the handler waits for that thread.
     */
    private ExecutionResult run(final String sqlText) {
        final boolean lent = lendIfForeign();
        // The handler held nothing of the engine while it ran code of its own: it reads again for the statement.
        final boolean parked = ScriptedRequest.resume();
        try {
            return engine.execute(sqlText);
        } finally {
            ScriptedRequest.parkAgain(parked);
            endLent(lent);
        }
    }

    /**
     * Begins a lent statement when the calling thread is not the session's own; answers whether it did. The engine
     * admits it only while the handler runs: once it has returned, its statement no longer holds the engine. A
     * session made outside a handler and outside a request has no statement that holds the engine, so another
     * thread's statement is one of its own.
     */
    private boolean lendIfForeign() {
        if (Thread.currentThread() == owner || call == null && ownerRequest == null) {
            return false;
        }
        engine.beginLentStatement(lentScope);
        if (ownerRequest != null && !ownerRequest.holdsEngineAlone()) {
            engine.endLentStatement();
            // The request went alone as the handler started its thread; a thread made some other way is not
            // known to it, and its statement would run beside other sessions' with nothing held.
            throw new IllegalStateException("A statement sent from a thread the procedure's handler did not"
                + " start through threading cannot run beside other sessions' statements");
        }
        return true;
    }

    /** Ends what {@link #lendIfForeign} began. */
    private void endLent(final boolean lent) {
        if (lent) {
            engine.endLentStatement();
        } else if (Thread.currentThread() == owner) {
            // A USE or a BEGIN the statement ran is where the next lent statement stands.
            lentScope = engine.lendableScope();
        }
    }

    /**
     * {@link #sql(String)}, its refusal answered rather than thrown (see {@link SnowparkOutcome}). A statement the
     * engine ran and refused reads as Snowpark's SnowparkSQLException does: Snowpark's code for a failed query, 1304,
     * the failed statement's query ID, then the refusal's code in six digits and its SQLSTATE, as the connector writes
     * a failure: {@code (1304): <id>: 090239 (25000): Modifying a transaction that has started at a different scope
     * is not allowed.} (live-verified); the outcome also carries the refusal's vendor code, the connector's wording
     * and the refusal's own text, as the exception's {@code sql_error_code}, {@code message} and
     * {@code raw_message}. One refused before it ran reads as the exception's own text.
     *
     * @param sqlText the statement
     * @return its result, or the engine's refusal
     */
    public SnowparkOutcome attempt(final String sqlText) {
        try {
            return SnowparkOutcome.of(sql(sqlText));
        } catch (final RuntimeException refused) {
            if (refused.getCause() == null) {
                return SnowparkOutcome.refusedWith(refused.toString());
            }
            final boolean parked = ScriptedRequest.resume();
            final String queryId;
            try {
                queryId = engine.lastQueryId();
            } finally {
                ScriptedRequest.parkAgain(parked);
            }
            final Throwable failure = refused.getCause();
            final FailureCode client = FailureCode.ofClient(failure);
            final FailureCode code = client != null ? client : FailureCode.of(failure);
            final String message = String.format(Locale.ROOT, "%06d", Integer.valueOf(code.code())) + " ("
                + code.state() + "): " + failure.getMessage();
            return SnowparkOutcome.refusedWith("(1304): " + queryId + ": " + message, queryId, code.code(), message,
                failure.getMessage(), code.state());
        }
    }

    /**
     * The owner's rights temporary-object refusal, in Snowflake's words — the same rule and the same
     * sentence the Java/Scala session applies, because live applies it to both.
     */
    private void rejectTemporaryObjectUnderOwnersRights(final String sqlText) {
        if (!ownersRights) {
            return;
        }
        final String kind = TemporaryObjectStatements.temporaryObjectKind(sqlText);
        if (kind != null) {
            throw new RuntimeException(
                "Stored procedure execution error: Unsupported statement type 'temporary " + kind + "'.");
        }
    }

    /**
     * Quiet existence probe for the shim's save_as_table paths: resolves through the catalog without
     * executing a statement, so a missing table does not produce an engine ERROR log entry the way a
     * failing probe query would.
     */
    public boolean tableExists(final String tableName) {
        // On a thread the handler started the probe reads where the session stands, as a statement it sends does,
        // and only while the handler runs: the refusal of a thread that outlived it is not an answer of "missing".
        final boolean lent = lendIfForeign();
        final boolean parked = ScriptedRequest.resume();
        try {
            // The shim hands over the name the handler wrote — save_as_table('shim_target') — which is
            // an identifier reference, not a resolved name. Catalog resolution matches exactly, so the
            // bare form has to be folded here or the probe answers "missing" for a table that exists
            // and the writer appends to a second one.
            return engine.getCatalog().resolveTable(SqlIdentifiers.canonicalText(tableName)) != null;
        } catch (final RuntimeException e) {
            return false;
        } finally {
            ScriptedRequest.parkAgain(parked);
            endLent(lent);
        }
    }

    public List<Row> table(final String tableName) {
        try {
            final boolean lent = lendIfForeign();
            final boolean parked = ScriptedRequest.resume();
            try {
                return engine.executeQuery("SELECT * FROM " + tableName).getRows();
            } finally {
                ScriptedRequest.parkAgain(parked);
                endLent(lent);
            }
        } catch (final Exception e) {
            throw new RuntimeException("Error reading table: " + e.getMessage(), e);
        }
    }
}
