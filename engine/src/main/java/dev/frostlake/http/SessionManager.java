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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Manages HTTP sessions for concurrent users
 * Handles session creation, retrieval, and cleanup
 *
 * <p>A session that sits idle longer than the timeout is ended, as Snowflake ends one after four hours without
 * activity: every request that names it, a client's heartbeat included, counts as activity. A timeout of 0 keeps
 * every session until it is released.
 *
 * <p>The sweep's thread only judges: a session it finds idle is ended for its clients at once, and what the session
 * left - its open transaction, what it created TEMPORARY - is rolled back and dropped on a thread of its own, which
 * may wait for the engine behind another session's statement without keeping the sweep from the sessions after it.
 */
public class SessionManager {
    private static final Logger logger = LoggerFactory.getLogger(SessionManager.class);

    private final Map<String, SessionContext> sessions;
    private final long sessionTimeoutMs;
    private volatile ExpiredSessionListener expiredSessionListener;
    private final ScheduledExecutorService cleanupExecutor;
    /** Ends the sessions the sweep found idle (see {@link #sweepIdle}). */
    private final ExecutorService endExecutor;
    /** The sessions the sweep found idle whose end is still owed. */
    private final Queue<SessionContext> owedEnds = new ConcurrentLinkedQueue<SessionContext>();
    /** Held while owed ends are made, so that whoever needs them all made can wait for the one under way. */
    private final Object endingOwed = new Object();
    private final String defaultDatabase;
    private final String defaultSchema;

    /** Snowflake's four hours: a session policy's SESSION_IDLE_TIMEOUT_MINS defaults to 240. */
    private static final long DEFAULT_TIMEOUT_MS = 4L * 60 * 60 * 1000;
    /** The idle sweep runs at most this far apart, and a quarter of the timeout apart when that is sooner. */
    private static final long MAX_SWEEP_MS = 5L * 60 * 1000;
    private static final long MIN_SWEEP_MS = 1000L;

    public SessionManager() {
        this(DEFAULT_TIMEOUT_MS);
    }

    public SessionManager(final long sessionTimeoutMs) {
        this(null, null, sessionTimeoutMs);
    }

    /** A manager whose new sessions start in the server's configured default database/schema. */
    public SessionManager(final String defaultDatabase, final String defaultSchema) {
        this(defaultDatabase, defaultSchema, DEFAULT_TIMEOUT_MS);
    }

    public SessionManager(final String defaultDatabase, final String defaultSchema,
                          final long sessionTimeoutMs) {
        this.defaultDatabase = defaultDatabase;
        this.defaultSchema = defaultSchema;
        this.sessions = new ConcurrentHashMap<>();
        this.sessionTimeoutMs = sessionTimeoutMs;
        this.cleanupExecutor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable r) {
                final Thread t = new Thread(r, "SessionCleanup");
                t.setDaemon(true);
                return t;
            }
        });
        this.endExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable r) {
                final Thread t = new Thread(r, "SessionEnd");
                t.setDaemon(true);
                return t;
            }
        });

        // Start cleanup task to remove expired sessions; with no timeout there is nothing to sweep.
        if (sessionTimeoutMs > 0) {
            startCleanupTask(sweepPeriodMs(sessionTimeoutMs));
        }
    }

    /**
     * How far apart the idle sweep runs for a timeout: a quarter of it, between a second and five minutes, so a
     * session ends within a quarter of its timeout of going idle.
     *
     * @param timeoutMs the idle timeout
     * @return the period, in milliseconds
     */
    static long sweepPeriodMs(final long timeoutMs) {
        return Math.max(MIN_SWEEP_MS, Math.min(MAX_SWEEP_MS, timeoutMs / 4));
    }

    /** How long a session may sit idle before it is ended, in milliseconds; 0 when sessions never idle out. */
    public long getSessionTimeoutMs() {
        return sessionTimeoutMs;
    }

    private void startCleanupTask(final long periodMs) {
        cleanupExecutor.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                try {
                    cleanupExpiredSessions();
                } catch (final Exception e) {
                    logger.error("Error during session cleanup", e);
                }
            }
        }, periodMs, periodMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Create a new session
     */
    public SessionContext createSession() {
        final SessionContext context = new SessionContext(
            UUID.randomUUID().toString(), defaultDatabase, defaultSchema);
        sessions.put(context.getSessionId(), context);
        logger.info("Created new session: {}", context.getSessionId());
        return context;
    }

    /**
     * Get or create session by ID
     */
    public SessionContext getOrCreateSession(final String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return createSession();
        }

        final SessionContext context = sessions.get(sessionId);
        if (context != null) {
            context.touch();
            return context;
        }
        // putIfAbsent: two first requests racing on one id must end up in ONE session.
        final SessionContext created = new SessionContext(sessionId, defaultDatabase, defaultSchema);
        final SessionContext raced = sessions.putIfAbsent(sessionId, created);
        if (raced != null) {
            raced.touch();
            return raced;
        }
        logger.info("Created session with provided ID: {}", sessionId);
        return created;
    }

    /**
     * Get existing session
     */
    public SessionContext getSession(final String sessionId) {
        final SessionContext context = sessions.get(sessionId);
        if (context != null) {
            context.touch();
        }
        return context;
    }

    /**
     * Remove a session
     */
    public void removeSession(final String sessionId) {
        final SessionContext removed = sessions.remove(sessionId);
        if (removed != null) {
            logger.info("Removed session: {}", sessionId);
        }
    }

    /**
     * Removes a session that ended, unless another one has started under its id since.
     *
     * @param sessionId the session's id
     * @param session   the session that ended
     * @return false where the id names another session by now, which stays
     */
    public boolean removeSession(final String sessionId, final SessionContext session) {
        if (sessions.remove(sessionId, session)) {
            logger.info("Removed session: {}", sessionId);
            return true;
        }
        return !sessions.containsKey(sessionId);
    }

    /**
     * Clean up expired sessions
     */
    private void cleanupExpiredSessions() {
        sweepIdle(sessionTimeoutMs);
    }

    /**
     * One round of the idle sweep: every session idle for longer than {@code idleMs} is ended for its clients - no
     * request of it runs any more, and the server holds no session under its id - and handed to a thread of its
     * own for the rest of its end, which {@link #expireSessionsIdleFor} does at once. That end needs the engine,
     * and waits for it behind a statement of another session; the sweep does not, and goes on to the next session.
     *
     * @param idleMs how long a session may sit idle before it is ended
     * @return how many sessions were found idle
     */
    int sweepIdle(final long idleMs) {
        int found = 0;
        for (final Map.Entry<String, SessionContext> entry : sessions.entrySet()) {
            if (entry.getValue().endIfIdle(idleMs) && sessions.remove(entry.getKey(), entry.getValue())) {
                found++;
                owedEnds.add(entry.getValue());
            }
        }
        if (found > 0) {
            try {
                endExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        endOwed();
                    }
                });
            } catch (final RejectedExecutionException stopping) {
                // The manager shuts down under a last round: the round ends what it found itself.
                endOwed();
            }
        }
        return found;
    }

    /** Makes the ends the sweep left owed, one session after the other. */
    private void endOwed() {
        synchronized (endingOwed) {
            int ended = 0;
            for (SessionContext session = owedEnds.poll(); session != null; session = owedEnds.poll()) {
                end(session);
                ended++;
            }
            if (ended > 0) {
                logger.info("Cleaned up {} expired sessions", ended);
            }
        }
    }

    /** Tells the listener that a session ended. */
    private void end(final SessionContext session) {
        logger.debug("Cleaned up expired session: {}", session.getSessionId());
        final ExpiredSessionListener listener = expiredSessionListener;
        if (listener != null) {
            try {
                listener.expired(session);
            } catch (final RuntimeException failed) {
                // One session's cleanup must not stop the sweep from ending the rest.
                logger.warn("Ending expired session {} failed: {}", session.getSessionId(), failed.getMessage());
            }
        }
    }

    /**
     * End every session idle for longer than {@code idleMs}: each is removed from the map and then handed
     * to the {@link ExpiredSessionListener}, which rolls back its open transaction and drops the engine's
     * state for it — what releasing a session does. Removing the map entry alone used to leave an expired
     * session's transaction running, listed in SHOW TRANSACTIONS with its locks held, for the server's life.
     *
     * <p>A session with a request that runs or waits to run is not idle, however long ago the request came: ending
     * it rolled the transaction back that its statement had just answered success in.
     *
     * @param idleMs how long a session may sit idle before it is ended
     * @return how many sessions were ended
     */
    public int expireSessionsIdleFor(final long idleMs) {
        return endSessions(idleMs, false);
    }

    /**
     * Ends every session, as {@link #expireSessionsIdleFor} ends an idle one; a session whose request still runs
     * ends once that request is over. The sessions the sweep found idle have ended too by the time this returns.
     *
     * @return how many sessions were ended
     */
    public int endAllSessions() {
        final int ended = endSessions(-1L, true);
        endOwed();
        return ended;
    }

    private int endSessions(final long idleMs, final boolean all) {
        int removed = 0;
        for (final Map.Entry<String, SessionContext> entry : sessions.entrySet()) {
            if ((all || entry.getValue().endIfIdle(idleMs)) && sessions.remove(entry.getKey(), entry.getValue())) {
                removed++;
                end(entry.getValue());
            }
        }
        if (removed > 0) {
            logger.info("Cleaned up {} expired sessions", removed);
        }
        return removed;
    }

    /**
     * Who is told about each expired session; the engine that owns the sessions registers itself here.
     *
     * @param listener the listener, or null for none
     */
    public void setExpiredSessionListener(final ExpiredSessionListener listener) {
        this.expiredSessionListener = listener;
    }

    /**
     * Get active session count
     */
    public int getActiveSessionCount() {
        return sessions.size();
    }

    /**
     * Shutdown the session manager
     */
    public void shutdown() {
        logger.info("Shutting down session manager");
        cleanupExecutor.shutdown();
        endExecutor.shutdown();
        try {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            if (!cleanupExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                cleanupExecutor.shutdownNow();
            }
            if (!endExecutor.awaitTermination(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                endExecutor.shutdownNow();
            }
        } catch (final InterruptedException e) {
            cleanupExecutor.shutdownNow();
            endExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        sessions.clear();
    }
}
