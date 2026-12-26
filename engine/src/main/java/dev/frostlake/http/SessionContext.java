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

package dev.frostlake.http;

import dev.frostlake.RequestSession;
import dev.frostlake.SessionState;
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.executor.StatementCount;
import dev.frostlake.security.SessionSettings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-session context tracking user state
 * Each HTTP session has its own database/schema context
 */
public class SessionContext implements RequestSession {
    /** How many texts of requests that did more than read a session keeps to judge as it ends. */
    private static final int KEPT_TEXTS = 16;
    /** The longest such text kept. */
    private static final int KEPT_TEXT_CHARACTERS = 1 << 16;

    private final String sessionId;
    private final long createdAt;
    private final AtomicLong lastAccessTime;

    private volatile String currentDatabase;
    private volatile String currentSchema;
    // The session's current warehouse, once one of its statements has run; before that the engine's applies.
    private volatile String currentWarehouse;
    private volatile boolean warehouseSettled;
    private volatile boolean autoCommit;
    // The autocommit mode the session's client last declared on a request, or null before one did.
    private Boolean clientAutoCommit;
    private volatile boolean inTransaction;
    // How many statements a request of this session may hold when it declares no count of its own.
    // It starts at 1, as the account's does, and follows an ALTER SESSION that moves it.
    private volatile int multiStatementCount = 1;
    // Whether the session was opened read-only: its requests may only read, whatever each one says.
    private volatile boolean readOnly;
    private volatile Long transactionId;
    // Whether a request of the session may have created something that goes with the session when it ends: a
    // temporary object, a file on a temporary stage. A session none of whose requests could has none.
    private volatile boolean mayHoldTemporary;
    // The texts of the session's requests that did more than read, while they are few: what tells, as the session
    // ends, whether any of them could create such a thing. Guarded by itself.
    private final Set<String> beyondReading = new LinkedHashSet<String>();
    // The tokens of the session's requests, in the order they came, which a cancel reaches without waiting for them;
    // and which of them runs, the others waiting for the session, or null when none does. Guarded by the list.
    private final List<StatementCancellation> requests = new ArrayList<StatementCancellation>();
    private StatementCancellation running;
    // The name the client gave each of those requests, beside its token, or null for one it gave none: what a
    // cancel that names its request finds it by. Guarded by the list of tokens.
    private final List<String> requestNames = new ArrayList<String>();
    // What the session's requests run one at a time on. It lives as long as the session's context does, so a request
    // that kept the context past the session's end still meets the session's end on it.
    private final SessionState state = new SessionState();
    // How many requests of the session have come and are not answered yet, running or waiting to run, and whether
    // the session has ended. Guarded by the lifecycle object, which is held for these two alone and never across a
    // wait.
    private final Object lifecycle = new Object();
    private int requestsInFlight;
    private boolean ended;

    // Session-specific variables (for stored procedures)
    private final Map<String, Object> sessionVariables;
    // The parameters ALTER SESSION sets and the variables SET defines, this session's own.
    private final SessionSettings settings = new SessionSettings();

    public SessionContext() {
        this(UUID.randomUUID().toString(), null, null);
    }

    public SessionContext(final String sessionId) {
        this(sessionId, null, null);
    }

    /** A session starting where the server's configured defaults point. */
    public SessionContext(final String sessionId, final String defaultDatabase,
                          final String defaultSchema) {
        this.sessionId = sessionId;
        this.createdAt = System.currentTimeMillis();
        this.lastAccessTime = new AtomicLong(System.currentTimeMillis());
        this.currentDatabase = defaultDatabase;
        this.currentSchema = defaultSchema;
        this.autoCommit = true;
        this.inTransaction = false;
        this.sessionVariables = new HashMap<>();
    }

    /** This session's parameters and variables, which the engine reads while one of its requests runs. */
    public SessionSettings getSettings() {
        return settings;
    }

    public void touch() {
        lastAccessTime.set(System.currentTimeMillis());
    }

    public boolean isExpired(final long timeoutMs) {
        return (System.currentTimeMillis() - lastAccessTime.get()) > timeoutMs;
    }

    /** The object the session's requests run one at a time on, and its end waits for them on. */
    public SessionState getState() {
        return state;
    }

    /**
     * A request of the session comes: from here to {@link #requestLeaves} the session is not idle, however long the
     * request runs or waits to run.
     *
     * @return false where the session has ended, and the request must not run
     */
    public boolean requestEnters() {
        synchronized (lifecycle) {
            if (ended) {
                return false;
            }
            requestsInFlight++;
        }
        touch();
        return true;
    }

    /** A request {@link #requestEnters} let in is over: the session idles from now, not from when the request came. */
    public void requestLeaves() {
        touch();
        synchronized (lifecycle) {
            requestsInFlight--;
        }
    }

    /**
     * Ends the session where it has idled: no request of it runs or waits to run, and none came for longer than the
     * time given. Decided in one step with {@link #requestEnters}, so a request either came first and the session
     * stays, or finds the session ended.
     *
     * @param timeoutMs how long a session may sit idle
     * @return whether the session ended here
     */
    public boolean endIfIdle(final long timeoutMs) {
        synchronized (lifecycle) {
            if (ended || requestsInFlight > 0 || !isExpired(timeoutMs)) {
                return false;
            }
            ended = true;
            return true;
        }
    }

    /**
     * A request of the session, or work done in it, may create what goes with the session when it ends: a temporary
     * object, a file on a temporary stage. Said before the request runs.
     */
    public void mayCreateTemporary() {
        mayHoldTemporary = true;
        synchronized (beyondReading) {
            beyondReading.clear();
        }
    }

    /**
     * A request of the session does more than read: its text is kept, for the session's end to judge whether it
     * could create what goes with the session. Said before the request runs. Only a few texts are kept, and no long
     * one: a session that sends more of them, or one too long to read a second time, is taken to hold something,
     * and is read for it as it ends.
     *
     * @param sql the request's text
     */
    public void runsBeyondReading(final String sql) {
        if (mayHoldTemporary) {
            return;
        }
        synchronized (beyondReading) {
            if (sql != null && sql.length() <= KEPT_TEXT_CHARACTERS
                    && (beyondReading.size() < KEPT_TEXTS || beyondReading.contains(sql))) {
                beyondReading.add(sql);
                return;
            }
        }
        mayCreateTemporary();
    }

    /**
     * Whether anything that ran in the session may have created a temporary object or put a file on a temporary
     * stage, whatever its requests' texts tell.
     *
     * @return false where only the texts {@link #ranBeyondReading} answers could have
     */
    public boolean mayHoldTemporary() {
        return mayHoldTemporary;
    }

    /**
     * The texts of the session's requests that did more than read, where they were few enough to keep.
     *
     * @return the texts, each once
     */
    public List<String> ranBeyondReading() {
        synchronized (beyondReading) {
            return new ArrayList<String>(beyondReading);
        }
    }

    /** The session ends: no request of it runs from here on. Called holding {@link #getState}. */
    public void markEnded() {
        synchronized (lifecycle) {
            ended = true;
        }
    }

    /** Whether the session has ended: released, logged out, expired or aborted. */
    public boolean isEnded() {
        synchronized (lifecycle) {
            return ended;
        }
    }

    // Getters and setters

    public String getSessionId() {
        return sessionId;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public long getLastAccessTime() {
        return lastAccessTime.get();
    }

    public String getCurrentDatabase() {
        return currentDatabase;
    }

    public void setCurrentDatabase(final String currentDatabase) {
        this.currentDatabase = currentDatabase;
    }

    public String getCurrentSchema() {
        return currentSchema;
    }

    public void setCurrentSchema(final String currentSchema) {
        this.currentSchema = currentSchema;
    }

    /** The session's current warehouse, or null for none; meaningful once {@link #isWarehouseSettled()}. */
    public String getCurrentWarehouse() {
        return currentWarehouse;
    }

    /** Whether a statement of this session has run, so that the warehouse it left current is the session's own. */
    public boolean isWarehouseSettled() {
        return warehouseSettled;
    }

    /** Records the warehouse a statement of this session left current; null for none. */
    public void setCurrentWarehouse(final String currentWarehouse) {
        this.currentWarehouse = currentWarehouse;
        this.warehouseSettled = true;
    }

    /** How many statements a request may hold when it declares no count of its own; 0 means any. */
    public int getMultiStatementCount() {
        return multiStatementCount;
    }

    /**
     * Follow an exact {@code ALTER SESSION SET/UNSET MULTI_STATEMENT_COUNT} this session just ran, so
     * the next request that declares no count of its own is gated by what the client asked for. Any
     * other statement leaves the value alone.
     */
    public void followStatementCount(final String sql) {
        final Integer assigned = StatementCount.assignedCount(sql);
        if (assigned != null) {
            multiStatementCount = assigned.intValue();
        }
    }

    public boolean isAutoCommit() {
        return autoCommit;
    }

    public void setAutoCommit(final boolean autoCommit) {
        this.autoCommit = autoCommit;
    }

    /**
     * Follow the autocommit mode a request declares. A declared mode that differs from the one the
     * session's previous declaring request carried — or the first one the session sees — becomes the
     * session's AUTOCOMMIT setting, exactly as {@code ALTER SESSION SET AUTOCOMMIT} would set it. A
     * request that declares nothing, or repeats the mode already declared, leaves the setting where it
     * stands: a client that sends its mode on every request switches the session exactly when that mode
     * switches, and an {@code ALTER SESSION SET AUTOCOMMIT} it runs in between stays in force.
     *
     * @param declared the request's autocommit mode, or null when it declares none
     */
    public synchronized void followClientAutoCommit(final Boolean declared) {
        if (declared == null || declared.equals(clientAutoCommit)) {
            return;
        }
        clientAutoCommit = declared;
        autoCommit = declared.booleanValue();
    }

    public boolean isInTransaction() {
        return inTransaction;
    }

    public void setInTransaction(final boolean inTransaction) {
        this.inTransaction = inTransaction;
    }

    public Long getTransactionId() {
        return transactionId;
    }

    public void setTransactionId(final Long transactionId) {
        this.transactionId = transactionId;
    }

    public synchronized Object getVariable(final String name) {
        return sessionVariables.get(name);
    }

    public synchronized void setVariable(final String name, final Object value) {
        sessionVariables.put(name, value);
    }

    public synchronized void clearVariables() {
        sessionVariables.clear();
    }

    /** Whether the session was opened read-only, so that every request in it must only read. */
    public boolean isReadOnly() {
        return readOnly;
    }

    public void setReadOnly(final boolean readOnly) {
        this.readOnly = readOnly;
    }

    /**
     * A request of the session came: a cancel reaches it from here to {@link #requestEnded}, once none that came
     * before it runs.
     *
     * @param token its token
     */
    public void requestCame(final StatementCancellation token) {
        requestCame(token, null);
    }

    /**
     * {@link #requestCame(StatementCancellation)} for a request its client named: a cancel that names it reaches it
     * and no other of the session's (see {@link #cancelRequest}).
     *
     * @param token its token
     * @param name  the id the client gave the request, or null where it gave none
     */
    public void requestCame(final StatementCancellation token, final String name) {
        synchronized (requests) {
            requests.add(token);
            requestNames.add(name);
        }
    }

    /**
     * A request runs, no other of the session beside it.
     *
     * @param token its token; one no {@link #requestCame} told of is not followed
     */
    public void requestRuns(final StatementCancellation token) {
        synchronized (requests) {
            if (holds(token)) {
                running = token;
            }
        }
    }

    /**
     * A request is answered.
     *
     * @param token its token
     */
    public void requestEnded(final StatementCancellation token) {
        synchronized (requests) {
            for (int i = 0; i < requests.size(); i++) {
                if (requests.get(i) == token) {
                    requests.remove(i);
                    requestNames.remove(i);
                    break;
                }
            }
            if (running == token) {
                running = null;
            }
        }
    }

    /** Cancels the statement the session runs, or the first that waits to run; nothing where it has no request. */
    public void cancelRunning() {
        final StatementCancellation token;
        synchronized (requests) {
            token = running != null ? running : requests.isEmpty() ? null : requests.get(0);
        }
        if (token != null) {
            token.cancel();
        }
    }

    /**
     * Cancels the request of the session's the client named, running or waiting to run, and no other: a cancel that
     * reaches the server once its statement is answered cancels nothing, whatever the session runs by then.
     *
     * @param name the id the client gave the request it cancels
     * @return whether a request of that name was there to cancel
     */
    public boolean cancelRequest(final String name) {
        final List<StatementCancellation> named = new ArrayList<StatementCancellation>();
        synchronized (requests) {
            for (int i = 0; i < requests.size(); i++) {
                if (name.equals(requestNames.get(i))) {
                    named.add(requests.get(i));
                }
            }
        }
        for (final StatementCancellation token : named) {
            token.cancel();
        }
        return !named.isEmpty();
    }

    private boolean holds(final StatementCancellation token) {
        for (final StatementCancellation request : requests) {
            if (request == token) {
                return true;
            }
        }
        return false;
    }
}
