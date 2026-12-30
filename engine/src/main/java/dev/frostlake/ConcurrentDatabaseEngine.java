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

package dev.frostlake;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.AccountParameters;
import dev.frostlake.executor.CatalogReadings;
import dev.frostlake.executor.ReadOnlyRequest;
import dev.frostlake.executor.RelationShapeOnly;
import dev.frostlake.executor.SessionOnlyRequest;
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.executor.StatementCountMismatch;
import dev.frostlake.executor.StatementsLeavingNothing;
import dev.frostlake.functions.scalar.file.NamedStage;
import dev.frostlake.http.ExpiredSessionListener;
import dev.frostlake.http.SessionContext;
import dev.frostlake.http.SessionManager;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.User;
import dev.frostlake.security.PasswordSignIn;
import dev.frostlake.security.SessionDirectory;
import dev.frostlake.security.SignIn;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.transaction.EngineLockRelease;
import dev.frostlake.transaction.OptimisticRead;
import dev.frostlake.transaction.OptimisticReadGate;
import dev.frostlake.transaction.OptimisticWrite;
import dev.frostlake.transaction.OptimisticWriteGate;
import dev.frostlake.transaction.ScriptedLocks;
import dev.frostlake.transaction.ScriptedRequest;
import dev.frostlake.transaction.TableLockGate;
import dev.frostlake.transaction.Transaction;
import dev.frostlake.transaction.TransactionManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Thread-safe wrapper around DatabaseEngine for concurrent multi-user access
 * Manages sessions and ensures proper isolation between concurrent requests.
 *
 * <p>Read-only requests run side by side under a shared lock and every other request alone, or beside the others
 * where sessions compute their statements side by side (see {@link EngineAccess}). A wrapper over an engine other
 * clients in the JVM use too (see {@link #sharing}) serves its requests under the same locks as those clients'
 * statements, so a request and an in-process connection's statement run beside each other as two requests do.
 */
public class ConcurrentDatabaseEngine {
    private static final Logger logger = LoggerFactory.getLogger(ConcurrentDatabaseEngine.class);

    private final DatabaseEngine engine;
    private final SessionManager sessionManager;
    /** The engine's locks, which every client of the engine serves its requests under. */
    private final EngineAccess access;
    private final ReentrantReadWriteLock engineLock;
    /** What requests have read of the catalog to judge statements, kept while no request runs alone. */
    private final CatalogReadings catalogReadings;
    /** Whether a session over HTTP starts only for a user who gives their password. */
    private final boolean signInRequired;
    /** Whether the engine is shared with in-process connections, and goes on serving them when this shuts down. */
    private final boolean sharesEngine;
    /** Whether sessions compute their DML statements beside each other (see {@link OptimisticWrite}). */
    private final boolean parallelWrites;
    /**
     * Holds the engine's data still: a request that only reads shares it for as long as it runs, and a statement
     * that computed its changes beside others takes it alone to apply them (see {@link OptimisticWrite}). Taken
     * after the engine's lock, never before it, and by nothing that holds the engine alone, which needs no more.
     */
    private final EngineDataLock dataLock;

    // Each session's entry in the engine's directory of abortable sessions, by session id. The directory holds an
    // entry weakly, so this map is what keeps it for as long as the session lives.
    private final ConcurrentHashMap<String, AbortableHttpSession> abortable =
        new ConcurrentHashMap<String, AbortableHttpSession>();

    /** How many times a thread that held nothing of the engine asked for it here (see {@link #engineAsks}). */
    private final AtomicLong engineAsks = new AtomicLong();

    public ConcurrentDatabaseEngine() {
        this(new DatabaseEngine());
    }

    /** A concurrent wrapper honoring the given configuration (database.default / schema.default). */
    public ConcurrentDatabaseEngine(final EngineConfig config) {
        this(new DatabaseEngine(config));
    }

    private ConcurrentDatabaseEngine(final DatabaseEngine engine) {
        this(engine, false);
    }

    private ConcurrentDatabaseEngine(final DatabaseEngine engine, final boolean sharesEngine) {
        this.engine = engine;
        this.sharesEngine = sharesEngine;
        this.access = sharesEngine ? engine.access() : engine.ownAccess();
        this.parallelWrites = access.parallelWrites();
        // New sessions start where the engine's configuration points, exactly like the engine's
        // own bootstrap session, and idle out after http.session.idleTimeoutMinutes (Snowflake's four hours
        // unless set; 0 keeps them until they are released).
        this.sessionManager = new SessionManager(
            engine.getConfig().getDefaultDatabase() == null ? null
                : engine.getConfig().getDefaultDatabase().toUpperCase(Locale.ROOT),
            engine.getConfig().getDefaultDatabase() == null ? null
                : engine.getConfig().getDefaultSchema().toUpperCase(Locale.ROOT),
            engine.getConfig().getSessionIdleTimeoutMinutes() * 60L * 1000L);
        this.engineLock = access.engineLock();
        this.dataLock = access.dataLock();
        this.catalogReadings = access.readings();
        this.signInRequired = engine.getConfig().isHttpPasswordAuthentication();
        // An expired session is ended the way a released one is — its transaction rolled back and the
        // engine's state for it dropped — rather than merely forgotten by the manager.
        this.sessionManager.setExpiredSessionListener(new ExpiredSessionListener() {
            @Override
            public void expired(final SessionContext session) {
                endSession(session);
            }
        });
        logger.info("Initialized concurrent Frostlake engine");
    }

    /**
     * A concurrent wrapper over an engine other clients in this JVM use too - the engine
     * {@code jdbc:frostlake:direct:<name>} connections share (see {@code DatabaseDriver.directEngine}) - so the
     * wrapper's sessions and those connections read and write one database. Its requests run under the engine's own
     * locks (see {@link DatabaseEngine#access}), which those connections' statements run under too: queries beside
     * each other, whichever client sent them, and a request that changes anything alone. Each session stays its
     * own: its role, its database and schema, and its transaction, which no other session reads before COMMIT.
     * Shutting the wrapper down ends its sessions and leaves the engine running.
     *
     * @param engine the engine
     * @return the wrapper
     */
    public static ConcurrentDatabaseEngine sharing(final DatabaseEngine engine) {
        return new ConcurrentDatabaseEngine(engine, true);
    }

    /**
     * Execute SQL in a session context
     */
    public ExecutionResult execute(final String sql, final SessionContext session) {
        return execute(sql, session, null);
    }

    /**
     * Runs a statement the server composes to open a session as its login asks - the USE of the namespace the
     * connection names, the parameters it carries. The session ran no such statement: it takes no query ID, the
     * history does not list it, and one that is refused is the login's to answer, not an error to log.
     *
     * @param sql     the statement
     * @param session the session being opened
     * @return the statement's result
     */
    public ExecutionResult executeForLogin(final String sql, final SessionContext session) {
        final ExecutionResult[] answer = new ExecutionResult[1];
        engine.getExecutor().runUnrecorded(new Runnable() {
            @Override
            public void run() {
                answer[0] = execute(sql, session);
            }
        });
        return answer[0];
    }

    /**
     * Execute SQL in a session context, the session first following the autocommit mode the client
     * declares for this request (see {@link SessionContext#followClientAutoCommit(Boolean)}).
     *
     * @param sql the statement text
     * @param session the session to run in
     * @param clientAutoCommit the request's autocommit mode, or null when it declares none
     * @return the statement's result
     */
    public ExecutionResult execute(final String sql, final SessionContext session,
                                   final Boolean clientAutoCommit) {
        return execute(sql, session, clientAutoCommit, null);
    }

    /**
     * Execute SQL in a session context once the session is prepared for it: what {@code first} does is done under
     * what the statement holds of the engine, before the statement runs, so the request waits for the engine once
     * and nothing the preparation found changes before the statement has run (see {@link SessionPreparation}).
     *
     * @param sql              the statement text
     * @param session          the session to run in
     * @param clientAutoCommit the request's autocommit mode, or null when it declares none
     * @param first            what prepares the session, or null where nothing does
     * @return the statement's result, or null where the preparation said the statement must not run
     */
    public ExecutionResult execute(final String sql, final SessionContext session,
                                   final Boolean clientAutoCommit, final SessionPreparation first) {
        if (session == null) {
            throw new IllegalArgumentException("Session context is required");
        }
        // Refused before it is registered again: an aborted session that registered anew could be aborted anew.
        requireLiveSession(session);
        admit(session);
        // A request sent from inside one this thread runs - a handler's - runs under what that one holds, and ends
        // no session as it returns: ending one takes the engine alone, which the thread holds. The request around it
        // ends them once it holds nothing, as a statement sent through a connection from inside another leaves it.
        final boolean inside = access.heldByCurrentThread();
        try {
            return executeInSession(sql, session, clientAutoCommit, false, first);
        } finally {
            session.requestLeaves();
            if (!inside) {
                // A session this request aborted — its own included — ends now that the request holds no lock.
                engine.getSessionDirectory().endAborted();
                if (session.getSettings().isAborted()) {
                    // The request of a session another one aborted is answered once the session has ended: its
                    // transaction rolled back and its locks released, as live answers it. Another request may be
                    // ending the session as this one returns; this waits for it, or ends the session itself.
                    endSession(session);
                }
            }
        }
    }

    /**
     * Lists in the query history a request refused for the number of statements it holds, before any of it ran: the
     * account keeps a failed row of it, under its text without the comment it opens with (live-verified).
     *
     * @param sql     the request's text
     * @param session the session it was sent to
     * @param refusal why it is refused
     */
    public void recordRefusedRequest(final String sql, final SessionContext session,
                                     final StatementCountMismatch refusal) {
        if (session.getSettings().isAborted()) {
            return;
        }
        execute(sql, session, null, new SessionPreparation() {
            @Override
            public boolean prepare(final PreparingSession prepared) {
                engine.getExecutor().failChildStatement(engine.getExecutor().beginChildStatement(sql, null), sql,
                    refusal);
                return false;
            }
        });
    }

    /**
     * Make a session abortable by SYSTEM$ABORT_SESSION under the number CURRENT_SESSION() answers in it. An
     * aborted session ends as a released one does, so its next request names no live session.
     */
    private void registerForAbort(final SessionContext session) {
        if (abortable.containsKey(session.getSessionId())) {
            return;
        }
        final AbortableHttpSession entry = new AbortableHttpSession(this, session);
        if (abortable.putIfAbsent(session.getSessionId(), entry) == null) {
            engine.getSessionDirectory().register(entry.sessionNumber(), entry);
        }
    }

    /**
     * Refuses every request of a session SYSTEM$ABORT_SESSION ended, COMMIT and ROLLBACK included, as the account
     * refuses the requests of a terminated session (error 390111): the session no longer exists, so nothing it sends
     * runs. A client that keeps the session's context after the abort sent its writes and DDL on, and they ran and
     * committed; its COMMIT answered success although the abort had rolled the transaction back.
     *
     * @param session the session a request runs in
     */
    private static void requireLiveSession(final SessionContext session) {
        if (session.getSettings().isAborted()) {
            throw new RuntimeException(SessionDirectory.SESSION_GONE);
        }
    }

    /**
     * Counts a request in to its session, which is not idle from here to {@link SessionContext#requestLeaves}, and
     * refuses the request of a session that has ended - released, logged out or expired - as the request of an
     * aborted one is refused.
     *
     * @param session the session the request names
     */
    private static void admit(final SessionContext session) {
        if (!session.requestEnters()) {
            throw new RuntimeException(SessionDirectory.SESSION_GONE);
        }
    }

    /**
     * Refuses a request that came for a session before the session ended and reaches its turn only after: the
     * session's transaction is rolled back and its temporary objects are dropped by then, and whatever the request
     * began would stay with nobody to end it. Called holding the session's state.
     *
     * @param session the session a request runs in
     */
    private static void requireOpenSession(final SessionContext session) {
        if (session.isEnded()) {
            throw new RuntimeException(SessionDirectory.SESSION_GONE);
        }
        requireLiveSession(session);
    }

    /**
     * Runs a request in a session.
     *
     * @param sql              the statement text
     * @param session          the session to run in
     * @param clientAutoCommit the request's autocommit mode, or null when it declares none
     * @param ending           whether the request is the rollback that ends the session, which runs although the
     *                         session was aborted
     * @param first            what prepares the session once the request holds the engine, or null
     * @return the statement's result, or null where the preparation said the statement must not run
     */
    private ExecutionResult executeInSession(final String sql, final SessionContext session,
                                             final Boolean clientAutoCommit, final boolean ending,
                                             final SessionPreparation first) {
        session.touch();
        final SessionState state = stateOf(session);
        synchronized (state) {
            if (!ending) {
                requireOpenSession(session);
                // Registered under the session's state, so a session that has ended is not registered again.
                registerForAbort(session);
            }
            session.requestRuns(StatementCancellation.offered());
            // A request sent from inside one this thread runs reads the catalog as that one does, and leaves it
            // what it has bound.
            final boolean inside = access.heldByCurrentThread();
            if (!inside) {
                CatalogReadings.bind(catalogReadings);
            }
            // Under the session's lock, so the mode applied below is the one this request declared.
            session.followClientAutoCommit(clientAutoCommit);
            if (!inside) {
                engineAsks.incrementAndGet();
            }
            try {
                // What the request holds of the engine while it runs is decided from its text and the bodies its
                // names reach (see EngineAccess).
                return access.run(sql, session, new HeldRequest() {
                    @Override
                    public ExecutionResult run(final boolean readOnly, final OptimisticWriteGate computing,
                                               final ScriptedLocks scripted, final OptimisticReadGate reading) {
                        // Said before the request runs: one that fails part-way keeps what it created. A request
                        // sent from inside another is told to read whatever its text is, so its text alone tells.
                        if (!(readOnly && !inside)) {
                            session.runsBeyondReading(sql);
                        }
                        if (first != null && !prepared(session, first)) {
                            return null;
                        }
                        return runLocked(sql, session, readOnly, ending, computing, scripted, reading);
                    }
                });
            } catch (final Exception e) {
                if (engine.getExecutor().isUnrecorded()) {
                    logger.debug("Refused in session {}: {}", session.getSessionId(), e.getMessage());
                } else {
                    logger.error("Error executing SQL in session {}: {}",
                        session.getSessionId(), e.getMessage(), e);
                }
                throw e;
            } finally {
                if (!inside) {
                    CatalogReadings.unbind();
                }
            }
        }
    }

    /**
     * Runs a request in its session's scope, once it holds the engine: the engine's lock, or its monitor where the
     * engine is shared.
     *
     * @param sql      the statement text
     * @param session  the session to run in
     * @param readOnly  whether the request holds the shared lock only
     * @param ending    whether the request is the rollback that ends the session
     * @param computing how a statement that computes its changes under the shared lock takes the engine alone, or
     *                  null for a request that does not
     * @param scripted  the holds of a request that runs its statements beside other sessions' requests, or null
     * @param reading   how a query that reads without holding the engine's data comes to hold it, or null
     * @return the statement's result
     */
    private ExecutionResult runLocked(final String sql, final SessionContext session, final boolean readOnly,
                                      final boolean ending, final OptimisticWriteGate computing,
                                      final ScriptedLocks scripted, final OptimisticReadGate reading) {
        // A request sent from inside one this thread runs - a handler's, through a session of the wrapper - finds
        // that request's session bound to the thread, and puts it back as it ends: the request around it goes on
        // in its own database and schema, with its own settings and in its own transaction.
        final LentScope outer = engine.getCatalog().currentSessionScope() == null
            && engine.getSecurityManager().getSessionContext().getBoundSettings() == null
            ? null : engine.lendableScope();
        EngineLockRelease outerRelease = null;
        boolean mayWait = false;
        try {
            if (reading != null) {
                OptimisticRead.begin(reading);
            }
            if (computing != null) {
                OptimisticWrite.begin(computing);
            }
            if (scripted != null) {
                ScriptedRequest.begin(scripted);
            }
            if (!ending) {
                // Judged again under the engine's lock: an abort that another request carried out while this
                // one waited for the engine must still stop it before it runs.
                requireLiveSession(session);
                // So must a cancel that named the request while it waited for its session or for the engine.
                StatementCancellation.refuseCanceledBeforeItsTurn();
            }
            // Apply session context before execution (inside lock for thread safety)
            applySessionContext(session);
            if (!readOnly) {
                // A statement that waits for another session's table lock gives the engine's lock up
                // meanwhile, so the holder's own requests can end its transaction (see TableLockGate). The
                // session's context is bound to this thread, so nothing of it moves while it waits.
                outerRelease = TableLockGate.register(access.lockRelease());
                mayWait = true;
            }

            final long startTime = System.currentTimeMillis();
            final ExecutionResult result;
            try {
                // A query that read without holding the data judged what it read as it had its rows, inside the
                // statement (see OptimisticRead): a table written since leaves it the answer of that moment.
                result = engine.execute(sql);
            } catch (final RuntimeException failed) {
                // A request that fails part-way keeps what its earlier statements did, so the
                // session must take it back: a transaction a BEGIN opened stays open in the session
                // (live-verified — CURRENT_TRANSACTION() is still set, the session reads its own
                // rows, and COMMIT or ROLLBACK ends it), and a USE stays in force. Left uncaptured,
                // the transaction stayed with this pooled thread, the session's next request cleared
                // it, and SHOW TRANSACTIONS listed it for the server's lifetime under no session.
                captureSessionContext(session);
                throw failed;
            } catch (final Error escaped) {
                // So does one an Error ends: the transaction is the session's still, and holds its locks.
                captureSessionContext(session);
                throw escaped;
            }
            final long duration = System.currentTimeMillis() - startTime;

            logger.debug("Executed SQL in session {} ({}ms): {}",
                session.getSessionId(), duration, sql.substring(0, Math.min(50, sql.length())));

            // Update session context after execution (reads this thread's scope, so it must run
            // before the finally block clears it)
            captureSessionContext(session);

            return result;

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
            if (outer == null) {
                TableLockGate.unregister();
                clearScopes();
            } else {
                if (mayWait) {
                    TableLockGate.restore(outerRelease);
                }
                restoreScopes(outer);
            }
        }
    }

    /** Takes the engine alone for a request that may change anything, the catalog included. */
    private void lockAlone() {
        asks();
        access.lockAlone();
    }

    /** Shares the engine and its data with the other requests that only read. */
    private void lockShared() {
        asks();
        access.lockShared();
    }

    /** Counts a wait for the engine, where the calling thread holds nothing of it yet. */
    private void asks() {
        if (!access.heldByCurrentThread()) {
            engineAsks.incrementAndGet();
        }
    }

    /**
     * How many times a thread that held nothing of the engine asked for it through this wrapper so far: once for a
     * request, whatever it then holds and however often it gives the engine up and takes it back while it runs,
     * and once for each sign-in, each piece of work done in a session's scope and each session's end that needs
     * the engine. What tells how many times a client's call waited for the engine.
     *
     * @return the count
     */
    public long engineAsks() {
        return engineAsks.get();
    }

    /** Lets go of what {@link #lockShared} took. */
    private void unlockShared() {
        dataLock.unshare();
        engineLock.readLock().unlock();
    }

    /**
     * Drops this thread's per-session scopes (idempotent) — a failed statement must not leak its session's context
     * into whatever runs on this pooled thread next — and unbinds the transaction, which belongs to the session (its
     * request captured it) and not to this thread, which serves other sessions next.
     */
    private void clearScopes() {
        engine.getCatalog().clearSessionScope();
        engine.getTransactionManager().clearSessionAutoCommit();
        engine.getQueryResultCache().clearSessionScope();
        engine.getSecurityManager().getSessionContext().unbindSettings();
        engine.getTransactionManager().setCurrentTransaction(null);
    }

    /**
     * Binds to this thread again what the request around the one that ends had bound: its session's database,
     * schema and warehouse, autocommit mode, place in the query history, settings and transaction.
     *
     * @param outer what the thread had bound as the inner request began
     */
    private void restoreScopes(final LentScope outer) {
        engine.getCatalog().restoreSessionScope(outer.catalogScope());
        engine.getTransactionManager().beginSessionAutoCommit(outer.autoCommit());
        if (outer.historySession() == null) {
            engine.getQueryResultCache().clearSessionScope();
        } else {
            engine.getQueryResultCache().beginSessionScope(outer.historySession());
        }
        if (outer.settings() == null) {
            engine.getSecurityManager().getSessionContext().unbindSettings();
        } else {
            engine.getSecurityManager().getSessionContext().bindSettings(outer.settings());
        }
        engine.getTransactionManager().setCurrentTransaction(outer.transactionId());
    }

    /**
     * The object a session's requests synchronize on: the session's own, for as long as anything holds the session,
     * so two requests of one session synchronize on the SAME object whenever they come, the session's end included.
     */
    private static SessionState stateOf(final SessionContext session) {
        return session.getState();
    }

    /**
     * The results a query would answer in a session, each with its columns and no rows, compiled as a view's body is
     * (see {@link RelationShapeOnly}) and never run: what the Snowflake driver's describe asks of a prepared statement.
     * It takes no query ID and no history row, and leaves the session as it was. A query that does not compile is
     * refused as it would be when run.
     *
     * @param sql     the query, its placeholders written as values
     * @param session the session it would run in
     * @return its results, without rows
     */
    public List<ResultSet> shapeOf(final String sql, final SessionContext session) {
        try {
            return inSession(session, new SessionWork<List<ResultSet>>() {
                @Override
                public List<ResultSet> run(final DatabaseEngine bound) {
                    final boolean previous = RelationShapeOnly.begin();
                    try {
                        return bound.getExecutor().executeUnrecorded(sql);
                    } finally {
                        RelationShapeOnly.end(previous);
                    }
                }
            });
        } catch (final IOException unreachable) {
            throw new IllegalStateException(unreachable);
        }
    }

    /**
     * Does work on the engine in a session's scope - its current database and schema, its role, its settings and its
     * transaction - alone, as a request of the session runs, and leaves the session as it was: no statement runs, so
     * nothing is recorded and the session takes nothing back.
     *
     * @param session the session
     * @param work    the work
     * @param <T>     what it answers
     * @return what it answers
     * @throws IOException where the work reads or writes a file and fails
     */
    public <T> T inSession(final SessionContext session, final SessionWork<T> work) throws IOException {
        requireLiveSession(session);
        admit(session);
        try {
            synchronized (stateOf(session)) {
                requireOpenSession(session);
                // The work may put a file on a temporary stage of the session's.
                session.mayCreateTemporary();
                lockAlone();
                try {
                    return inScope(session, work);
                } finally {
                    engineLock.writeLock().unlock();
                }
            }
        } finally {
            session.requestLeaves();
        }
    }

    /**
     * Prepares a session that runs no statement of its own in this call: what {@code first} does - a sign-in, a
     * role, a look at the catalog - is done sharing the engine as a request that only reads does, the calling thread
     * waiting for the engine once. A thread that holds the engine already does it under what it holds.
     *
     * @param session the session
     * @param first   what prepares it
     * @return what the preparation answered
     */
    public boolean prepare(final SessionContext session, final SessionPreparation first) {
        requireLiveSession(session);
        admit(session);
        try {
            synchronized (stateOf(session)) {
                requireOpenSession(session);
                final boolean inside = access.heldByCurrentThread();
                if (!inside) {
                    lockShared();
                }
                try {
                    return prepared(session, first);
                } finally {
                    if (!inside) {
                        unlockShared();
                    }
                }
            }
        } finally {
            session.requestLeaves();
        }
    }

    /**
     * Does a request's preparation in its session's scope, once the request holds the engine and before its
     * statement runs: the session is bound to the thread as for a statement, takes back what the preparation changed
     * of it - its database and schema after a USE - and is unbound again, so the statement starts as after a
     * request that ran before it.
     *
     * @param session the session
     * @param first   the preparation
     * @return what the preparation answered: false where the request's statement must not run
     */
    private boolean prepared(final SessionContext session, final SessionPreparation first) {
        requireLiveSession(session);
        // The token a client may cancel the request by is its statement's: the preparation's statements take none.
        final StatementCancellation offered = StatementCancellation.offered();
        StatementCancellation.offer(null);
        // Sent from inside a request this thread runs, it puts that request's session back as it ends.
        final LentScope outer = engine.getCatalog().currentSessionScope() == null
            && engine.getSecurityManager().getSessionContext().getBoundSettings() == null
            ? null : engine.lendableScope();
        applySessionContext(session);
        try {
            final boolean goesOn = first.prepare(new PreparingSession() {
                @Override
                public boolean signIn(final String loginName, final String password) {
                    try {
                        return signInHolding(session, loginName, password);
                    } finally {
                        // The sign-in bound the session's settings for itself and unbound them, and placed the
                        // session where its user's defaults say.
                        applySessionContext(session);
                    }
                }

                @Override
                public ResultSet run(final String sql) {
                    // Nothing else may run here: the request may hold no more than a query does.
                    if (!ReadOnlyRequest.reads(sql) && !SessionOnlyRequest.candidate(sql)) {
                        throw new IllegalArgumentException("A session is prepared by statements that read or change"
                            + " the session alone");
                    }
                    final List<ResultSet> results = engine.getExecutor().executeUnrecorded(sql);
                    return results == null || results.isEmpty() ? null : results.get(results.size() - 1);
                }
            });
            captureSessionContext(session);
            return goesOn;
        } finally {
            if (outer == null) {
                clearScopes();
            } else {
                restoreScopes(outer);
            }
            StatementCancellation.offer(offered);
        }
    }

    /** {@link #inSession}'s work, once it holds the engine. */
    private <T> T inScope(final SessionContext session, final SessionWork<T> work) throws IOException {
        try {
            applySessionContext(session);
            return work.run(engine);
        } finally {
            clearScopes();
        }
    }

    /**
     * Execute query and return single result set
     */
    public ResultSet executeQuery(final String sql, final SessionContext session) {
        final ExecutionResult result = execute(sql, session);
        if (!result.isSuccess()) {
            throw new RuntimeException("Query execution failed: " + result.getErrorMessage());
        }
        if (result.getResultSets().isEmpty()) {
            return new ResultSet(List.of());
        }
        return result.getResultSets().get(0);
    }

    /**
     * Apply session context to engine
     */
    private void applySessionContext(final SessionContext session) {
        try {
            // Bind this session's context to the CURRENT THREAD instead of mutating the shared engine
            // state: statements from different sessions run concurrently under the read lock, and the
            // old useDatabase/setAutoCommit calls clobbered one shared field — a USE in one session
            // leaked into another, and captureSessionContext then wrote the WRONG database back into
            // the session (which is how a session ended up pointed at another test's dropped clone).
            // The scopes are cleared in execute()'s finally.
            // The current warehouse is the session's own too: a USE WAREHOUSE in one session moved every
            // session's CURRENT_WAREHOUSE() while the engine kept a single one. A session that has run no
            // statement yet starts from its user's DEFAULT_WAREHOUSE, or from the engine's.
            final Catalog catalog = engine.getCatalog();
            catalog.beginSessionScope(session.getCurrentDatabase(), session.getCurrentSchema(),
                session.isWarehouseSettled() ? session.getCurrentWarehouse() : catalog.sessionStartWarehouse());
            engine.getTransactionManager().beginSessionAutoCommit(session.isAutoCommit());
            // LAST_QUERY_ID must follow the SESSION, not the pool thread that happens to serve this
            // statement: consecutive requests of one session land on different threads, and a
            // thread-keyed history would lose the previous statement's ID between them.
            engine.getQueryResultCache().beginSessionScope(session.getSessionId());
            // ALTER SESSION parameters and SET variables follow the session too: one engine-wide store
            // let a TIMEZONE, a QUERY_TAG or a variable set in one session reach every other.
            engine.getSecurityManager().getSessionContext().bindSettings(session.getSettings());

            // ALWAYS restore (or clear, when null) this session's transaction. The shared engine uses a
            // thread-local "current transaction", so if we skipped this when the session has none, the
            // session would inherit the previous session's transaction and see its uncommitted writes —
            // breaking multi-session READ COMMITTED isolation.
            engine.getTransactionManager().setCurrentTransaction(session.getTransactionId());
        } catch (final Exception e) {
            logger.warn("Error applying session context: {}", e.getMessage());
        }
    }

    /**
     * Bind the session's JSON_INDENT to this thread for rendering a statement's rows after the statement's own
     * scope has closed — read from the session's own settings, which only its statements see. The caller clears
     * it with {@code VariantJsonFormat.clearSessionScope}.
     *
     * @param session the session whose rows are rendered
     */
    public void bindJsonIndent(final SessionContext session) {
        engine.getSecurityManager().getSessionContext().bindSettings(session.getSettings());
        try {
            engine.bindJsonIndent();
        } finally {
            engine.getSecurityManager().getSessionContext().unbindSettings();
        }
    }

    /**
     * The zone a session's TIMEZONE names — its own, its user's or the account's — read from the session's own
     * settings, which only its statements see.
     *
     * @param session the session
     * @return the zone's name, or null where nothing names one
     */
    public String sessionTimezone(final SessionContext session) {
        engine.getSecurityManager().getSessionContext().bindSettings(session.getSettings());
        try {
            final Object zone = engine.getSecurityManager().getSessionContext().getSessionParameter("TIMEZONE");
            return zone == null ? null : zone.toString();
        } finally {
            engine.getSecurityManager().getSessionContext().unbindSettings();
        }
    }

    /**
     * A session's primary role, read from the session's own settings: its own once a USE ROLE set one, else the
     * engine's.
     *
     * @param session the session
     * @return the role's name
     */
    public String sessionRole(final SessionContext session) {
        engine.getSecurityManager().getSessionContext().bindSettings(session.getSettings());
        try {
            return engine.getSecurityManager().getSessionContext().getCurrentRole();
        } finally {
            engine.getSecurityManager().getSessionContext().unbindSettings();
        }
    }

    /**
     * A session's current warehouse: its own once a statement of it has run, else the one its first statement starts
     * from.
     *
     * @param session the session
     * @return the warehouse's name, or null for none
     */
    public String sessionWarehouse(final SessionContext session) {
        if (session.isWarehouseSettled()) {
            return session.getCurrentWarehouse();
        }
        engine.getSecurityManager().getSessionContext().bindSettings(session.getSettings());
        try {
            return engine.getCatalog().sessionStartWarehouse();
        } finally {
            engine.getSecurityManager().getSessionContext().unbindSettings();
        }
    }

    /**
     * A session parameter's value - the session's own, its user's or the account's, the zone this engine's account
     * sets among them (see {@link AccountParameters}) - read from the session's own settings, as SHOW PARAMETERS reads
     * it.
     *
     * @param session the session
     * @param name    the parameter's name, upper-cased
     * @return its value, or null where nothing sets it
     */
    public Object sessionParameter(final SessionContext session, final String name) {
        engine.getSecurityManager().getSessionContext().bindSettings(session.getSettings());
        try {
            final Object value = engine.getSecurityManager().getSessionContext().getSessionParameter(name);
            return value != null ? value : AccountParameters.value(engine.getCatalog(), name);
        } finally {
            engine.getSecurityManager().getSessionContext().unbindSettings();
        }
    }

    /**
     * Whether a session's CLIENT_RESULT_COLUMN_CASE_INSENSITIVE is TRUE - its own, its user's or the account's - read
     * from the session's own settings, as {@link #sessionTimezone} reads its zone.
     *
     * @param session the session
     * @return whether it is
     */
    public boolean resultColumnsCaseInsensitive(final SessionContext session) {
        engine.getSecurityManager().getSessionContext().bindSettings(session.getSettings());
        try {
            return engine.getSecurityManager().getSessionContext().resultColumnsCaseInsensitive();
        } finally {
            engine.getSecurityManager().getSessionContext().unbindSettings();
        }
    }

    /**
     * The user the engine's own statements run as, as CURRENT_USER() names it: the user of every session nobody
     * signed in to.
     *
     * @return the user's name
     */
    public String currentUser() {
        return engine.getSecurityManager().getSessionContext().getDisplayUser();
    }

    /**
     * The user a session's statements run as, as CURRENT_USER() names it there: the one who signed in to it, else
     * the engine's own.
     *
     * @param session the session
     * @return the user's name
     */
    public String sessionUser(final SessionContext session) {
        final String signedIn = session.getSettings().getUser();
        return signedIn != null ? signedIn : currentUser();
    }

    /**
     * Whether a session over HTTP starts only for a user who gives their password ({@code http.authentication}).
     *
     * @return whether a session has to be signed in to
     */
    public boolean requiresSignIn() {
        return signInRequired;
    }

    /**
     * A session as a request may resume it. Where the server asks for a sign-in that is none nobody signed in to, and
     * none whose user has been disabled or dropped since: such a user runs no further statement (documented).
     */
    private SessionContext resumable(final SessionContext session) {
        if (session == null || !signInRequired) {
            return session;
        }
        final SignIn signIn = session.getSettings().getSignIn();
        return signIn != null && signIn.userStands(engine.getCatalog()) ? session : null;
    }

    /**
     * Whether the name and the password a session was signed in to with would still open one: a request that gives
     * them again is let in to the session they opened only then.
     *
     * @param session the session
     * @return whether they hold, always so where the server asks for no sign-in
     */
    public boolean credentialsHold(final SessionContext session) {
        final SignIn signIn = session.getSettings().getSignIn();
        return !signInRequired || signIn != null && signIn.credentialsHold(engine.getCatalog());
    }

    /**
     * Signs a user in to a session by login name and password: the session's statements run as that user from here
     * on, in the user's default role - PUBLIC where the user has none they may use - with the secondary roles the
     * user's DEFAULT_SECONDARY_ROLES names.
     *
     * @param session   the session, which has run nothing yet
     * @param loginName the login name given
     * @param password  the password given
     * @return false where the name and the password stand for no user who may sign in, and the session is as it was
     */
    public boolean signIn(final SessionContext session, final String loginName, final String password) {
        lockShared();
        try {
            return signInHolding(session, loginName, password);
        } finally {
            unlockShared();
        }
    }

    /** {@link #signIn}'s work, once the calling thread shares the engine or holds it alone. */
    private boolean signInHolding(final SessionContext session, final String loginName, final String password) {
        final Catalog catalog = engine.getCatalog();
        final User user = PasswordSignIn.userFor(catalog, loginName, password);
        if (user == null) {
            return false;
        }
        final dev.frostlake.security.SessionContext context = engine.getSecurityManager().getSessionContext();
        session.getSettings().signIn(user);
        context.bindSettings(session.getSettings());
        final String warehouse;
        final String[] place;
        try {
            PasswordSignIn.startRoles(catalog, context, user);
            // The session starts where the user's defaults say, as far as its roles may use what they name.
            warehouse = PasswordSignIn.startWarehouse(catalog, engine.getSecurityManager(), user);
            place = PasswordSignIn.startNamespace(catalog, engine.getSecurityManager(), user);
        } finally {
            context.unbindSettings();
        }
        if (warehouse != null) {
            session.setCurrentWarehouse(warehouse);
        }
        if (place != null) {
            session.setCurrentDatabase(place[0]);
            session.setCurrentSchema(place[1]);
        }
        return true;
    }

    /**
     * Whether a login's name is a disabled user's: the login is then refused as disabled, whatever its password.
     *
     * @param loginName the name the login gives
     * @return whether a disabled user answers to it
     */
    public boolean isDisabledLogin(final String loginName) {
        lockShared();
        try {
            return PasswordSignIn.isDisabled(engine.getCatalog(), loginName);
        } finally {
            unlockShared();
        }
    }

    /**
     * Capture current engine state back to session
     */
    private void captureSessionContext(final SessionContext session) {
        try {
            session.setCurrentDatabase(engine.getCatalog().heldDatabaseName());
            session.setCurrentSchema(engine.getCatalog().heldSchemaName());
            session.setCurrentWarehouse(engine.getCatalog().getCurrentWarehouse());
            session.setAutoCommit(engine.isAutoCommit());
            // An aborted transaction the session has not acknowledged is still the session's to end.
            session.setInTransaction(engine.getTransactionManager().hasActiveTransaction()
                || engine.getTransactionManager().getAbortedTransaction() != null);
            session.setTransactionId(engine.getTransactionManager().getCurrentTransactionId());
        } catch (final Exception e) {
            logger.warn("Error capturing session context: {}", e.getMessage());
        }
    }

    // Session management

    public SessionContext createSession() {
        return sessionManager.createSession();
    }

    public SessionContext getOrCreateSession(final String sessionId) {
        engine.getSessionDirectory().endAborted();
        return sessionManager.getOrCreateSession(sessionId);
    }

    /** A live session, or null: a session SYSTEM$ABORT_SESSION ended is none. */
    public SessionContext getSession(final String sessionId) {
        engine.getSessionDirectory().endAborted();
        return resumable(sessionManager.getSession(sessionId));
    }

    /**
     * The session held under an id, or null, found without ending the sessions an abort left: ending one waits for the
     * engine, and a cancel must never wait behind the statement it cancels.
     *
     * @param sessionId the session's id
     * @return the session, or null
     */
    public SessionContext findSession(final String sessionId) {
        return resumable(sessionManager.getSession(sessionId));
    }

    public void removeSession(final String sessionId) {
        final AbortableHttpSession entry = abortable.remove(sessionId);
        if (entry != null) {
            engine.getSessionDirectory().unregister(entry.sessionNumber());
        }
        engine.getQueryResultCache().forgetSession(sessionId);
        sessionManager.removeSession(sessionId);
    }

    /**
     * Drops what is kept for a session that ended. A session a client started under the same id since - an expired
     * session's id, sent again without asking for the session itself - keeps its place and its history.
     */
    private void forgetEnded(final SessionContext session) {
        final String sessionId = session.getSessionId();
        final AbortableHttpSession entry = abortable.get(sessionId);
        if (entry != null && entry.serves(session) && abortable.remove(sessionId, entry)) {
            engine.getSessionDirectory().unregister(entry.sessionNumber());
        }
        if (sessionManager.removeSession(sessionId, session)) {
            engine.getQueryResultCache().forgetSession(sessionId);
        }
    }

    /**
     * End a session for good: roll back the transaction it left open, drop what it created TEMPORARY, then drop
     * everything the engine kept for it. Both a released session and an expired one end this way, so neither can
     * leave a transaction running with nobody to end it, nor a temporary table or function for the sessions after
     * it to find.
     *
     * @param session the session to end
     */
    public void endSession(final SessionContext session) {
        // A request of the session's that is still running ends first. A transaction it opened is the session's only
        // once the request captures it as it ends, so a session aborted while its request waits for a table lock is
        // judged after that request: the abort ends the wait at once. A request that came before the end and has not
        // run yet finds the session ended when its turn comes, and is refused.
        synchronized (stateOf(session)) {
            session.markEnded();
            endSessionNow(session);
        }
    }

    /**
     * Rolls back every transaction still open under an ending session's number: one its requests left without the
     * session holding it, or one whose ROLLBACK above failed, would otherwise keep its locks with nobody to end it.
     * Called under the engine's write lock.
     */
    private void rollBackLeftTransactions(final long sessionNumber) {
        final List<Transaction> left = new ArrayList<Transaction>();
        for (final Transaction open : engine.getTransactionManager().getActiveTransactions()) {
            if (open.getSessionNumber() != null && open.getSessionNumber().longValue() == sessionNumber
                    && !open.isStatementScoped()) {
                left.add(open);
            }
        }
        for (final Transaction open : left) {
            try {
                engine.getTransactionManager().rollBackLeft(open);
            } catch (final RuntimeException failed) {
                logger.warn("Rolling back a transaction ended session {} left failed: {}", sessionNumber,
                    failed.getMessage());
            }
        }
    }

    /** {@link #endSession}'s work, once no request of the session is running. */
    private void endSessionNow(final SessionContext session) {
        if (session.isInTransaction()) {
            try {
                // Under the engine's lock like any request: the idle sweep's thread is not a request thread. It
                // runs although the session was aborted, since it is what ends the session.
                executeInSession("ROLLBACK", session, null, true, null);
            } catch (final RuntimeException failed) {
                // The session goes regardless; its transaction's writes were never committed.
                logger.warn("Rolling back ended session {} failed: {}", session.getSessionId(), failed.getMessage());
            }
        }
        if (createdNothing(session) && !holdsTransaction(session)) {
            // Nothing that ran in the session could create what goes with it, and no transaction is open under
            // its number: it ends without waiting for the engine.
            forgetEnded(session);
            return;
        }
        if (!leavesAnything(session)) {
            // Nothing of the session's is left to drop or to roll back: it ends without a statement of any other
            // session waiting for it.
            forgetEnded(session);
            return;
        }
        if (access.parallelWrites() && !engine.getConfig().isWalEnabled() && droppedBeside(session)) {
            forgetEnded(session);
            return;
        }
        // What the session created TEMPORARY ends with it: under the engine's write lock, like the DROP it is.
        lockAlone();
        try {
            dropWhatSessionLeft(session);
        } finally {
            engineLock.writeLock().unlock();
        }
        forgetEnded(session);
    }

    /**
     * Whether nothing that ran in an ending session could create what goes with it - a temporary object, a file on
     * a temporary stage: its requests only read, or were statements that create nothing (see
     * {@link StatementsLeavingNothing}), judged here by their texts and not as each ran.
     */
    private static boolean createdNothing(final SessionContext session) {
        if (session.mayHoldTemporary()) {
            return false;
        }
        for (final String text : session.ranBeyondReading()) {
            if (!StatementsLeavingNothing.judged(text)) {
                return false;
            }
        }
        // A request that began meanwhile cannot be: the session is ended, and its state is held.
        return !session.mayHoldTemporary();
    }

    /**
     * Whether a transaction is open under an ending session's number, read holding nothing of the engine: the
     * transactions are kept for the threads of every session to read and write at once, and no request of this
     * session runs any more, so one that is not there now does not come to be. A reading that fails is taken to
     * have found one.
     */
    private boolean holdsTransaction(final SessionContext session) {
        final long number = session.getSettings().getSessionNumber();
        try {
            for (final Transaction open : engine.getTransactionManager().getActiveTransactions()) {
                if (open.getSessionNumber() != null && open.getSessionNumber().longValue() == number
                        && !open.isStatementScoped()) {
                    return true;
                }
            }
            return false;
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether an ending session leaves a transaction open under its number or anything it created TEMPORARY, read
     * sharing the engine and its data as a query does. No request of the session runs any more, so what is not
     * there now does not come to be.
     */
    private boolean leavesAnything(final SessionContext session) {
        final long number = session.getSettings().getSessionNumber();
        asks();
        access.lockShared();
        try {
            for (final Transaction open : engine.getTransactionManager().getActiveTransactions()) {
                if (open.getSessionNumber() != null && open.getSessionNumber().longValue() == number
                        && !open.isStatementScoped()) {
                    return true;
                }
            }
            return engine.holdsTemporaryObjectsOf(number);
        } catch (final RuntimeException unreadable) {
            return true;
        } finally {
            access.unlockShared();
        }
    }

    /**
     * Rolls back the transactions an ending session left and drops what it created TEMPORARY, sharing the engine:
     * a transaction is rolled back holding the data alone, as a ROLLBACK that ends one over rows and streams is,
     * and each database's temporary objects are dropped holding that database and the data alone, as a DROP in it
     * is. The sessions of other databases do not wait for it.
     *
     * @param session the session
     * @return false where a transaction it left must be ended holding the engine, and nothing was done
     */
    private boolean droppedBeside(final SessionContext session) {
        final long number = session.getSettings().getSessionNumber();
        final TransactionManager transactions = engine.getTransactionManager();
        final List<String> databases;
        final boolean files;
        asks();
        access.lockData();
        try {
            final List<Transaction> left = new ArrayList<Transaction>();
            for (final Transaction open : transactions.getActiveTransactions()) {
                if (open.getSessionNumber() != null && open.getSessionNumber().longValue() == number
                        && !open.isStatementScoped()) {
                    if (!transactions.endsOverRowsOnly(Long.valueOf(open.getId()))
                            && !transactions.endsOverRowsAndStreams(Long.valueOf(open.getId()))) {
                        return false;
                    }
                    left.add(open);
                }
            }
            for (final Transaction open : left) {
                try {
                    transactions.rollBackLeft(open);
                } catch (final RuntimeException failed) {
                    logger.warn("Rolling back a transaction ended session {} left failed: {}", number,
                        failed.getMessage());
                }
            }
            databases = engine.databasesHoldingTemporaryObjectsOf(number);
            files = engine.holdsTemporaryStageFilesOf(number);
            if (files) {
                try {
                    engine.discardTemporaryStageFilesOf(number);
                } catch (final RuntimeException failed) {
                    logger.warn("Discarding the temporary stage files of ended session {} failed: {}",
                        session.getSessionId(), failed.getMessage());
                }
            }
        } catch (final RuntimeException unreadable) {
            return false;
        } finally {
            access.unlockData();
        }
        for (final String database : databases) {
            asks();
            final EngineDatabaseHolds holds = access.lockLocal(database);
            try {
                engine.dropTemporaryObjectsOf(number, database);
            } catch (final RuntimeException failed) {
                logger.warn("Dropping the temporary objects of ended session {} in {} failed: {}",
                    session.getSessionId(), database, failed.getMessage());
            } finally {
                access.unlockLocal(holds);
            }
        }
        return true;
    }

    /** Rolls back the transactions an ending session left and drops what it created TEMPORARY. */
    private void dropWhatSessionLeft(final SessionContext session) {
        try {
            rollBackLeftTransactions(session.getSettings().getSessionNumber());
            engine.dropTemporaryObjectsOf(session.getSettings().getSessionNumber());
        } catch (final RuntimeException failed) {
            logger.warn("Dropping the temporary objects of ended session {} failed: {}", session.getSessionId(),
                failed.getMessage());
        }
    }

    /**
     * End every session idle for longer than {@code idleMs} now, rather than at the next scheduled sweep.
     *
     * @param idleMs how long a session may sit idle
     * @return how many sessions were ended
     */
    public int expireIdleSessions(final long idleMs) {
        return sessionManager.expireSessionsIdleFor(idleMs);
    }

    /** How long a session may sit idle before it is ended, in milliseconds; 0 when sessions never idle out. */
    public long getSessionIdleTimeoutMs() {
        return sessionManager.getSessionTimeoutMs();
    }

    public int getActiveSessionCount() {
        return sessionManager.getActiveSessionCount();
    }

    /**
     * The local file a stage file URL names — BUILD_STAGE_FILE_URL's {@code /api/files/<database>/<schema>/<stage>/<path>}
     * with each name canonical — found under the engine's read lock, so no statement changes the stage meanwhile.
     *
     * @param database the database, canonical
     * @param schema   the schema, canonical
     * @param stage    the stage's name, canonical
     * @param relative the file's stage-relative name
     * @return the file's local path, or null when no named stage has those names or it has no local directory
     */
    public Path stageFileUrlTarget(final String database, final String schema, final String stage,
                                   final String relative) {
        lockShared();
        try {
            return stageFile(database, schema, stage, relative);
        } finally {
            unlockShared();
        }
    }

    private Path stageFile(final String database, final String schema, final String stage, final String relative) {
        final NamedStage named = engine.getExecutor().namedStage(database, schema, stage);
        return named == null ? null : named.fileAt(relative);
    }

    // Component access

    public DatabaseEngine getEngine() {
        return engine;
    }

    public SessionManager getSessionManager() {
        return sessionManager;
    }

    /**
     * Shutdown the concurrent engine
     */
    public void shutdown() {
        logger.info("Shutting down concurrent Frostlake engine");
        if (sharesEngine) {
            // The engine goes on serving its other clients, so the sessions end as released ones do - every one,
            // however recently it ran: what each left open is rolled back, what it created TEMPORARY dropped.
            sessionManager.endAllSessions();
        }
        sessionManager.shutdown();
        if (!sharesEngine) {
            engine.shutdown();
        }
    }

}
