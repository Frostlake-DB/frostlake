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

package dev.frostlake.jdbc;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.EngineAccess;
import dev.frostlake.ExecutionResult;
import dev.frostlake.HeldRequest;
import dev.frostlake.RequestSession;
import dev.frostlake.executor.SessionZone;
import dev.frostlake.executor.StatementCanceledException;
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.security.AbortableSession;
import dev.frostlake.security.SessionContext;
import dev.frostlake.security.SessionDirectory;
import dev.frostlake.security.SessionSettings;
import dev.frostlake.transaction.EngineLockRelease;
import dev.frostlake.transaction.OptimisticRead;
import dev.frostlake.transaction.OptimisticReadGate;
import dev.frostlake.transaction.OptimisticWrite;
import dev.frostlake.transaction.OptimisticWriteGate;
import dev.frostlake.transaction.ScriptedLocks;
import dev.frostlake.transaction.ScriptedRequest;
import dev.frostlake.transaction.TableLockGate;
import dev.frostlake.transaction.TransactionManager;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Struct;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.Executor;

/**
 * Direct JDBC connection that wraps a DatabaseEngine instance without HTTP.
 * Used for testing and embedded usage.
 */
public class DirectConnection extends AbstractFrostlakeConnection
        implements AbortableSession, ResultColumnCase, SessionZoneSource {

    private final DatabaseEngine engine;
    private boolean closed = false;
    // This connection's own session context over the SHARED per-name engine, mirroring what a real
    // Snowflake connection carries. Every statement runs inside a per-thread scope built from these,
    // so a USE on one connection (possibly on another thread — the test harness runs bulk checks on
    // pool threads) can never leak into another connection's name resolution mid-statement.
    private String sessionDatabase;
    private String sessionSchema;
    private String sessionWarehouse;
    private boolean sessionAutoCommit;
    /** The user this connection's roles were last held to, so a switch of user is seen at its next statement. */
    private String rolesHeldTo;

    /**
     * The id of THIS connection's open transaction, or null when it has none.
     *
     * <p>The engine keeps its current transaction in a thread-local, so two connections driven from one
     * thread would otherwise share it and each would see the other's uncommitted rows. Live keeps them
     * apart, so the id is held here and rebound before every statement — the same mechanism the HTTP
     * front-end uses to isolate its sessions.
     */
    private volatile Long sessionTransactionId;
    /** Whether the connection's last statement left a transaction open, or one that was aborted. */
    private boolean sessionInTransaction;
    /**
     * The engine's locks, which this connection's statements run under as a session's requests over HTTP do; null
     * for a connection that shares the engine's own session, whose statements run alone.
     */
    private final EngineAccess access;
    /** One statement of the connection at a time, whichever threads send them. */
    private final Object statements = new Object();
    /** Guards {@link #runningOn} and {@link #endWhenOver} between the thread that runs and the one that ends. */
    private final Object lifecycle = new Object();
    /** What the engine's front end asks of this connection's session to decide what a statement holds. */
    private final RequestSession requestSession = new RequestSession() {
        @Override
        public boolean isAutoCommit() {
            return sessionAutoCommit;
        }

        @Override
        public boolean isInTransaction() {
            return sessionInTransaction;
        }

        @Override
        public Long getTransactionId() {
            return sessionTransactionId;
        }

        @Override
        public SessionSettings getSettings() {
            return sessionSettings;
        }

        @Override
        public String getCurrentDatabase() {
            return sessionDatabase;
        }

        @Override
        public String getCurrentSchema() {
            return sessionSchema;
        }
    };

    /** The session's MULTI_STATEMENT_COUNT (1 = single statement only, 0 = any). */
    private int multiStatementCount = 1;

    /**
     * This connection's ALTER SESSION parameters and SET variables, bound for each of its statements; or null for a
     * connection that shares the engine's own. Live keeps them per connection: a TIMEZONE, a QUERY_TAG or a variable
     * one connection sets is invisible to another connection to the same name.
     */
    private final SessionSettings sessionSettings;

    /** What a statement gets once SYSTEM$ABORT_SESSION ended this connection's session, as the account words it. */
    static final String SESSION_GONE = SessionDirectory.SESSION_GONE;

    /** Set once another statement aborted this connection's session; every later statement is refused. */
    private volatile boolean aborted;
    // Whether a column label is matched ignoring case: once the session set CLIENT_RESULT_COLUMN_CASE_INSENSITIVE to
    // TRUE, for the rest of the connection (see ResultColumnCase).
    private volatile boolean labelsIgnoreCase;
    /** The TIMEZONE the session named when its last statement ran, its own or inherited; null before any ran. */
    private volatile String sessionTimezone;
    /** Whether the aborted session held an open transaction, for the refusal's report. */
    private volatile boolean abortedInTransaction;
    /** The thread this connection's statement runs on, or null between statements. */
    private volatile Thread runningOn;
    /** Set when the session was aborted while its statement ran: the statement ends the session as it ends. */
    private volatile boolean endWhenOver;
    /** Set once the session has ended and what it left open was taken back: none of its statements begins any more. */
    private boolean ended;

    public DirectConnection(final DatabaseEngine engine) {
        this(engine, true);
    }

    /**
     * A connection to an engine.
     *
     * @param engine the engine
     * @param ownSession whether the connection keeps session parameters and variables of its own, as every connection
     *                   a driver URL opens does; false shares the engine's, for a caller that wraps an engine it
     *                   also reads directly
     */
    public DirectConnection(final DatabaseEngine engine, final boolean ownSession) {
        this.engine = engine;
        this.sessionDatabase = engine.getCurrentDatabase();
        this.sessionSchema = engine.getCurrentSchema();
        this.sessionWarehouse = ownSession ? engine.getCatalog().sessionStartWarehouse()
            : engine.getCatalog().getCurrentWarehouse();
        this.sessionAutoCommit = engine.isAutoCommit();
        this.sessionSettings = ownSession ? new SessionSettings() : null;
        this.access = ownSession ? engine.access() : null;
        if (sessionSettings != null) {
            engine.getSessionDirectory().register(sessionSettings.getSessionNumber(), this);
        }
    }

    @Override
    public String getSignedInUser() {
        return sessionSettings == null ? null : sessionSettings.getUser();
    }

    /**
     * SYSTEM$ABORT_SESSION named this connection's session. What it runs now ends at its next checkpoint, and a
     * statement it waits in for a table lock at once, rather than going on once the lock is free (see
     * StatementCancellation and TableLockWait), as the HTTP transport's session ends - unless what it runs now is
     * the abort itself: a session that aborts itself gets its answer first.
     */
    @Override
    public void abort() {
        abortedInTransaction = sessionTransactionId != null;
        aborted = true;
        if (sessionSettings != null
                && engine.getSecurityManager().getSessionContext().getBoundSettings() != sessionSettings) {
            sessionSettings.markAborted();
        }
    }

    /**
     * Roll back what the aborted session left open, and drop what it created TEMPORARY, once the aborting statement
     * is over. A statement of the session's that still runs - one that waits for a table lock - ends first: a
     * transaction it opened is the session's only once the statement captures it as it ends, so the session ends
     * then (see {@link #executeScoped}), and its write never lands.
     */
    @Override
    public void endAborted() {
        synchronized (lifecycle) {
            final Thread running = runningOn;
            if (running != null && running != Thread.currentThread()) {
                endWhenOver = true;
                return;
            }
            ended = true;
        }
        if (sessionSettings != null) {
            sessionSettings.markAborted();
        }
        endOwnTransaction();
        dropOwnTemporaryObjects();
    }

    /**
     * Refuse a statement on a session that was aborted, as the account does: the session is gone for good, so
     * every later statement gets the same answer.
     *
     * @throws SQLException when the session was aborted
     */
    void requireSession() throws SQLException {
        if (aborted) {
            endOwnTransaction();
            throw new FrostlakeSessionLostException(SESSION_GONE, abortedInTransaction);
        }
    }

    int getMultiStatementCount() {
        return multiStatementCount;
    }

    void setMultiStatementCount(final int count) {
        this.multiStatementCount = count;
    }

    /**
     * Execute one statement under THIS connection's session context: the context is bound to the
     * current thread for the statement's duration (so concurrent connections stay isolated on the
     * shared engine) and the post-statement context — a USE, an ALTER of autocommit, an opened or
     * closed transaction — is captured back into the connection.
     */
    ExecutionResult executeScoped(final String sql) {
        if (aborted) {
            throw new IllegalStateException(SESSION_GONE);
        }
        if (access == null) {
            return executeSharingSession(sql);
        }
        // A statement sent from inside one this thread runs - a handler's, through its session - runs under what
        // that one holds.
        final boolean inside = access.heldByCurrentThread();
        synchronized (statements) {
            if (!inside) {
                access.bindReadings();
            }
            try {
                // What the statement holds of the engine while it runs is decided from its text and the bodies its
                // names reach, as a session's request over HTTP is (see EngineAccess): a query beside the other
                // connections' queries, anything that may change more than rows alone.
                return access.run(sql, requestSession, new HeldRequest() {
                    @Override
                    public ExecutionResult run(final boolean readOnly, final OptimisticWriteGate computing,
                                               final ScriptedLocks scripted, final OptimisticReadGate reading) {
                        return executeHeld(sql, readOnly, computing, scripted, reading);
                    }
                });
            } finally {
                if (!inside) {
                    access.unbindReadings();
                    // A session this statement aborted - its own included - ends now that the statement holds
                    // nothing of the engine.
                    engine.getSessionDirectory().endAborted();
                    // So does this one when another session's statement aborted it while this statement ran.
                    final boolean ends;
                    synchronized (lifecycle) {
                        ends = endWhenOver;
                        endWhenOver = false;
                    }
                    if (ends) {
                        endAborted();
                    }
                }
            }
        }
    }

    /**
     * A statement of a connection that shares the engine's own session: alone, under the engine's locks where its
     * other clients run under them, on its monitor otherwise, as a statement sent to the engine itself runs.
     */
    private ExecutionResult executeSharingSession(final String sql) {
        EngineAccess made = engine.accessIfMade();
        if (made == null) {
            try {
                synchronized (engine) {
                    // Read again on the monitor: a client that asked for the engine's locks meanwhile waited for
                    // the statements on the monitor, and every statement after them runs under the locks.
                    made = engine.accessIfMade();
                    if (made == null) {
                        return executeHeld(sql, false, null, null, null);
                    }
                }
            } finally {
                if (made == null && !Thread.holdsLock(engine)) {
                    engine.getSessionDirectory().endAborted();
                }
            }
        }
        final EngineAccess locks = made;
        final ExecutionResult[] result = new ExecutionResult[1];
        try {
            locks.runAlone(new Runnable() {
                @Override
                public void run() {
                    result[0] = executeHeld(sql, false, null, null, null);
                }
            });
        } finally {
            // A session this statement aborted ends now that the statement holds nothing of the engine: ending it
            // waits for that session's own request, which may be waiting for the engine. A statement sent from
            // inside another leaves it to that one.
            if (!locks.heldByCurrentThread()) {
                engine.getSessionDirectory().endAborted();
            }
        }
        return result[0];
    }

    /** {@link #executeScoped}'s statement, run once it holds what it needs of the engine. */
    private ExecutionResult executeHeld(final String sql, final boolean readOnly, final OptimisticWriteGate computing,
                                        final ScriptedLocks scripted, final OptimisticReadGate reading) {
        // A cancel that reached the statement while it waited for the connection or for the engine ends it here.
        StatementCancellation.refuseCanceledBeforeItsTurn();
        final Thread outer;
        synchronized (lifecycle) {
            if (ended && runningOn == null) {
                // It waited for the engine while the connection was closed or its session aborted: what it began now
                // would be nobody's to end.
                throw StatementCanceledException.canceled();
            }
            outer = runningOn;
            runningOn = Thread.currentThread();
        }
        final Catalog catalog = engine.getCatalog();
        final TransactionManager transactions = engine.getTransactionManager();
        final SessionContext session = engine.getSecurityManager().getSessionContext();
        // A statement sent from inside one this thread runs - a handler's, through a connection - finds that
        // statement's session bound to the thread, and puts it back as it ends: the statement around it goes on
        // in its own database and schema, with its own settings and in its own transaction. Inside a statement
        // of this very connection it runs in the same session, and leaves the thread what it made of it.
        final String[] outerScope = catalog.currentSessionScope();
        final SessionSettings outerSettings = session.getBoundSettings();
        final boolean inOwnStatement = outer == Thread.currentThread();
        final boolean nested = !inOwnStatement && (outerScope != null || outerSettings != null);
        final boolean outerAutoCommit = transactions.isAutoCommit();
        final String outerHistory = engine.getQueryResultCache().boundSessionScope();
        final Long outerTransaction = transactions.getCurrentTransactionId();
        catalog.beginSessionScope(sessionDatabase, sessionSchema, sessionWarehouse);
        transactions.beginSessionAutoCommit(sessionAutoCommit);
        if (sessionSettings != null) {
            session.bindSettings(sessionSettings);
            // Its query IDs are its own: LAST_QUERY_ID and RESULT_SCAN read this connection's history, as an
            // HTTP session's read its own (see QueryResultCache).
            engine.getQueryResultCache().beginSessionScope(String.valueOf(sessionSettings.getSessionNumber()));
            // A user switched since this connection's last statement uses none of the roles it may not, the role
            // this connection set by USE ROLE included, as the engine's own session does (see setCurrentUser).
            final String user = engine.getCurrentUser();
            if (user != null && !user.equals(rolesHeldTo)) {
                engine.dropRolesTheUserMayNotUse();
                rolesHeldTo = user;
            }
        }
        // Restore this connection's transaction, or clear ANOTHER connection's: skipping that would
        // let this connection inherit whatever the previous one on this thread left open, and read
        // its uncommitted writes.
        bindOwnTransaction(transactions, nested);
        // A statement that waits for another connection's table lock gives the engine up meanwhile, so the
        // holder's own statements can end its transaction (see TableLockGate). The session's context is bound to
        // this thread, so nothing of it moves.
        final boolean mayWait = access != null && !readOnly;
        final EngineLockRelease displaced = mayWait ? TableLockGate.register(access.lockRelease()) : null;
        if (reading != null) {
            OptimisticRead.begin(reading);
        }
        if (computing != null) {
            OptimisticWrite.begin(computing);
        }
        if (scripted != null) {
            ScriptedRequest.begin(scripted);
        }
        try {
            // A query that read without holding the data judged what it read as it had its rows, inside the
            // statement (see OptimisticRead): a table written since leaves it the answer of that moment.
            return engine.execute(sql);
        } finally {
            if (reading != null) {
                OptimisticRead.end();
            }
            if (scripted != null) {
                ScriptedRequest.end();
            }
            if (computing != null) {
                OptimisticWrite.end();
            }
            if (mayWait) {
                TableLockGate.restore(displaced);
            }
            // Captured when the request fails too: a request of several statements that fails part-way
            // keeps what its earlier statements did — a transaction a BEGIN opened stays open in the
            // session (live-verified) — so the connection must take it as its own. Left on the thread
            // uncaptured, it was adopted by whichever connection ran next there, or orphaned.
            sessionDatabase = catalog.heldDatabaseName();
            sessionSchema = catalog.heldSchemaName();
            sessionWarehouse = catalog.getCurrentWarehouse();
            sessionAutoCommit = transactions.isAutoCommit();
            sessionTransactionId = transactions.getCurrentTransactionId();
            sessionInTransaction = transactions.hasActiveTransaction() || transactions.getAbortedTransaction() != null;
            if (sessionTransactionId != null) {
                // Known as a connection's from here on: see bindOwnTransaction.
                transactions.boundIsHeldByConnection();
            }
            if (session.resultColumnsCaseInsensitive()) {
                labelsIgnoreCase = true;
            }
            final Object timezone = session.getSessionParameter("TIMEZONE");
            sessionTimezone = timezone == null ? null : timezone.toString();
            if (nested) {
                catalog.restoreSessionScope(outerScope);
                transactions.beginSessionAutoCommit(outerAutoCommit);
                if (outerHistory == null) {
                    engine.getQueryResultCache().clearSessionScope();
                } else {
                    engine.getQueryResultCache().beginSessionScope(outerHistory);
                }
                if (outerSettings == null) {
                    session.unbindSettings();
                } else {
                    session.bindSettings(outerSettings);
                }
                transactions.setCurrentTransaction(outerTransaction);
            } else if (!inOwnStatement) {
                catalog.clearSessionScope();
                transactions.clearSessionAutoCommit();
                if (sessionSettings != null) {
                    engine.getQueryResultCache().clearSessionScope();
                    session.unbindSettings();
                }
            }
            synchronized (lifecycle) {
                runningOn = outer;
            }
        }
    }

    /**
     * Bind this connection's transaction for the statement about to run.
     *
     * <p>A connection with no transaction of its own must clear a binding left by ANOTHER connection,
     * or it reads that connection's uncommitted rows — but it must NOT clear a binding left by plain
     * engine use on the same thread, which the statement machinery carries between statements. Only a
     * transaction a connection took as its session's is known to belong to one, so only that one is cleared;
     * the transaction itself says so, since two engines number theirs alike. Nor does it run in the transaction of
     * a statement around it on this thread, which belongs to that statement's session, or in one the thread
     * began itself and another thread ended since.
     *
     * @param transactions the engine's transaction manager
     * @param nested       whether the statement was sent from inside one this thread runs in a session
     */
    private void bindOwnTransaction(final TransactionManager transactions, final boolean nested) {
        if (sessionTransactionId != null) {
            transactions.setCurrentTransaction(sessionTransactionId);
            return;
        }
        if (nested || transactions.isBoundHeldByConnection()) {
            transactions.setCurrentTransaction(null);
            return;
        }
        transactions.dropEndedBinding();
    }

    @Override
    public Statement createStatement() throws SQLException {
        checkClosed();
        return new DirectStatement(this, engine);
    }

    @Override
    public PreparedStatement prepareStatement(final String sql) throws SQLException {
        checkClosed();
        return new DirectPreparedStatement(this, engine, sql);
    }

    @Override
    public void close() throws SQLException {
        if (closed) {
            return;
        }
        closed = true;
        if (sessionSettings != null) {
            engine.getSessionDirectory().unregister(sessionSettings.getSessionNumber());
            // Its results stay readable by their IDs among the finished sessions' (see QueryResultCache).
            engine.getQueryResultCache().forgetSession(String.valueOf(sessionSettings.getSessionNumber()));
        }
        synchronized (lifecycle) {
            // A statement another thread still runs on this connection - one waiting for a table lock - ends at once,
            // as a cancel ends it (see TableLockWait), and the session ends once it is over (see executeScoped).
            final Thread running = runningOn;
            if (running != null && running != Thread.currentThread() && sessionSettings != null) {
                sessionSettings.markAborted();
                endWhenOver = true;
                return;
            }
            ended = true;
        }
        endOwnTransaction();
        dropOwnTemporaryObjects();
    }

    /**
     * Drop what this connection's session created TEMPORARY, as the session ends: a temporary object lives as long
     * as its session, and on an account a connection is one. A connection that shares the engine's own session
     * leaves its objects to the engine.
     */
    private void dropOwnTemporaryObjects() {
        if (sessionSettings == null) {
            return;
        }
        access.runAlone(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.dropTemporaryObjectsOf(sessionSettings.getSessionNumber());
                } catch (final RuntimeException ignored) {
                    // The session is gone either way; what could not be dropped goes when the engine shuts down.
                }
            }
        });
    }

    /**
     * Roll back the transaction this connection leaves open, as the HTTP front-end does when a session is
     * released: the session that owned it is gone, so nothing could ever COMMIT it, and it would otherwise
     * stay in SHOW TRANSACTIONS for the engine's lifetime. The thread's own binding is put back afterwards.
     */
    private void endOwnTransaction() {
        final Long open = sessionTransactionId;
        if (open == null) {
            return;
        }
        final Runnable rollback = new Runnable() {
            @Override
            public void run() {
                final TransactionManager transactions = engine.getTransactionManager();
                final Long bound = transactions.getCurrentTransactionId();
                transactions.setCurrentTransaction(open);
                try {
                    if (open.equals(transactions.getCurrentTransactionId())) {
                        transactions.rollback();
                    }
                } catch (final RuntimeException ignored) {
                    // The connection goes regardless; its transaction's writes were never committed.
                } finally {
                    transactions.setCurrentTransaction(open.equals(bound) ? null : bound);
                }
            }
        };
        EngineAccess made = access != null ? access : engine.accessIfMade();
        if (made == null) {
            synchronized (engine) {
                // Read again on the monitor: a client that asked for the engine's locks meanwhile waited for the
                // statements on the monitor, and what comes after them runs under the locks - on the monitor alone
                // the rollback would run beside the requests that hold only the locks.
                made = engine.accessIfMade();
                if (made == null) {
                    rollback.run();
                }
            }
        }
        if (made != null) {
            made.runAlone(rollback);
        }
        sessionTransactionId = null;
    }

    @Override
    public boolean isClosed() throws SQLException {
        return closed;
    }

    @Override
    public boolean labelsIgnoreCase() {
        return labelsIgnoreCase;
    }

    @Override
    public ZoneId sessionZone() {
        final ZoneId zone = sessionTimezone == null ? null : SessionZone.named(sessionTimezone);
        return zone != null ? zone : ZoneOffset.UTC;
    }

    /** Whether the connection wraps a type: the embedded engine behind it too. */
    @Override
    public boolean isWrapperFor(final Class<?> iface) throws SQLException {
        return iface == DatabaseEngine.class || super.isWrapperFor(iface);
    }

    @Override
    public <T> T unwrap(final Class<T> iface) throws SQLException {
        // The embedded engine behind this connection — how in-process harnesses reach engine-level
        // APIs (checkpointStateTo/restoreStateFrom) that have no SQL surface.
        if (iface == DatabaseEngine.class) {
            return iface.cast(engine);
        }
        return super.unwrap(iface);
    }

    @Override
    public boolean isValid(final int timeout) throws SQLException {
        requireValidTimeout(timeout);
        return !closed && !aborted;
    }

    @Override
    public void setAutoCommit(final boolean autoCommit) throws SQLException {
        checkClosed();
        // The connection's session context supplies the mode to every statement via executeScoped —
        // writing the engine's global flag here would leak the mode into other connections.
        this.sessionAutoCommit = autoCommit;
    }

    @Override
    public boolean getAutoCommit() throws SQLException {
        checkClosed();
        // The session's EFFECTIVE mode: an ALTER SESSION SET AUTOCOMMIT executed over this
        // connection moves it too, not just setAutoCommit.
        return sessionAutoCommit;
    }

    @Override
    public void commit() throws SQLException {
        checkClosed();
        requireSession();
        endTransaction("COMMIT");
    }

    @Override
    public void rollback() throws SQLException {
        checkClosed();
        requireSession();
        endTransaction("ROLLBACK");
    }

    /** A COMMIT can fail — of a transaction that was aborted, for one — and fails as a statement's does. */
    private void endTransaction(final String statement) throws SQLException {
        try {
            executeScoped(statement);
        } catch (final RuntimeException failed) {
            throw new SQLException(failed.getMessage(), failed);
        }
    }

    // Unimplemented methods required by Connection interface

    @Override
    public CallableStatement prepareCall(final String sql) throws SQLException {
        checkClosed();
        return new DirectCallableStatement(this, engine, sql);
    }

    @Override
    public java.sql.DatabaseMetaData getMetaData() throws SQLException {
        checkClosed();
        return new DirectDatabaseMetaData(this);
    }

    @Override
    public void setCatalog(final String catalog) throws SQLException {
        checkClosed();
        requireSession();
        executeScoped("USE DATABASE " + catalog);
    }

    @Override
    public String getCatalog() throws SQLException {
        checkClosed();
        return sessionDatabase;
    }

    @Override
    public PreparedStatement prepareStatement(final String sql, final int autoGeneratedKeys) throws SQLException {
        checkClosed();
        return new DirectPreparedStatement(this, engine, sql, autoGeneratedKeys);
    }

    @Override
    public PreparedStatement prepareStatement(final String sql, final int[] columnIndexes) throws SQLException {
        checkClosed();
        // Treat as RETURN_GENERATED_KEYS if column indexes specified
        return new DirectPreparedStatement(this, engine, sql, Statement.RETURN_GENERATED_KEYS);
    }

    @Override
    public PreparedStatement prepareStatement(final String sql, final String[] columnNames) throws SQLException {
        checkClosed();
        // Treat as RETURN_GENERATED_KEYS if column names specified
        return new DirectPreparedStatement(this, engine, sql, Statement.RETURN_GENERATED_KEYS);
    }

    @Override
    public Struct createStruct(final String typeName, final Object[] attributes) throws SQLException {
        checkClosed();
        // For Struct, we need attribute names, but JDBC createStruct doesn't provide them
        // Generate default attribute names: ATTR1, ATTR2, etc.
        final String[] attributeNames = new String[attributes.length];
        for (int i = 0; i < attributes.length; i++) {
            attributeNames[i] = "ATTR" + (i + 1);
        }
        return new DirectStruct(typeName, attributeNames, attributes);
    }

    @Override
    public void setSchema(final String schema) throws SQLException {
        checkClosed();
        requireSession();
        executeScoped("USE SCHEMA " + schema);
    }

    @Override
    public String getSchema() throws SQLException {
        checkClosed();
        return sessionSchema;
    }

    /**
     * The user this connection's statements run as, as CURRENT_USER() names it.
     *
     * @return the user's name
     */
    String userName() {
        return engine.getSecurityManager().getSessionContext().getDisplayUser();
    }

    @Override
    public void abort(final Executor executor) throws SQLException {
        close();
    }

}
