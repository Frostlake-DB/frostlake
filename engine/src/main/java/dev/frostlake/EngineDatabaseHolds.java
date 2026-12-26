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

import dev.frostlake.metastore.DatabaseReader;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * What one request holds of the engine's databases, each of which has a lock of its own beside the engine's (see
 * {@link EngineAccess}). The request shares a database from the moment it first reads it in the catalog; a
 * statement that changes one database's objects and names no other takes that database alone, sharing the engine,
 * so that only the requests that read that database wait for it. A request shares the databases it reads whether
 * it holds the engine's data shared or none of it: between two statements, in a statement that reads or computes
 * without the data, and in one that reads holding it still. A request that holds the engine alone, or all of the
 * data alone, takes nothing: no other statement changes anything under it.
 *
 * <p>No statement holds a database alone while it waits for anything else (see
 * {@link EngineScriptedLocks#aloneInDatabase}): a request that shares the data and meets a database held alone waits
 * for a statement on its way in, which lets the database go again when it finds the data shared, or for one that
 * holds the database sharing the data while it runs, which refuses what another request holds rather than wait.
 *
 * <p>One thread uses it, the request's own.
 */
final class EngineDatabaseHolds implements DatabaseReader {

    /** How long a request that shares a database past those queued for it waits between its first two tries. */
    private static final long PAST_WAIT_NANOS = 20_000L;

    /** The longest it waits between two tries, where a statement holds the database alone for as long as it runs. */
    private static final long LONGEST_PAST_WAIT_NANOS = 1_000_000L;

    private final ReentrantReadWriteLock engineLock;
    private final EngineDataLock dataLock;
    private final ConcurrentHashMap<String, ReentrantReadWriteLock> locks;

    /** The databases the request shares, by folded name. */
    private final Map<String, ReentrantReadWriteLock> shared = new HashMap<String, ReentrantReadWriteLock>();

    /** The database the request holds alone, by folded name, or null. */
    private String alone;
    private ReentrantReadWriteLock aloneLock;

    /**
     * What the request does on meeting a database another request holds alone, where it may not wait for it: it
     * holds a database alone and shares the data (see {@link LocalRefusal}); null where it waits.
     */
    private LocalRefusal refusal;

    EngineDatabaseHolds(final ReentrantReadWriteLock engineLock, final EngineDataLock dataLock,
                        final ConcurrentHashMap<String, ReentrantReadWriteLock> locks) {
        this.dataLock = dataLock;
        this.engineLock = engineLock;
        this.locks = locks;
    }

    /** A database's lock: one for each name, folded, so that two spellings of a name never have two. */
    private ReentrantReadWriteLock lockOf(final String key) {
        ReentrantReadWriteLock lock = locks.get(key);
        if (lock == null) {
            final ReentrantReadWriteLock made = new ReentrantReadWriteLock();
            lock = locks.putIfAbsent(key, made);
            if (lock == null) {
                lock = made;
            }
        }
        return lock;
    }

    private static String keyOf(final String database) {
        return database.toUpperCase(Locale.ROOT);
    }

    @Override
    public boolean holds(final String database) {
        if (engineLock.isWriteLockedByCurrentThread() || dataLock.holdsAll()) {
            return true;
        }
        final String key = keyOf(database);
        return key.equals(alone) || shared.containsKey(key);
    }

    @Override
    public void reading(final String database) {
        if (engineLock.isWriteLockedByCurrentThread() || dataLock.holdsAll()) {
            // It holds the engine alone, or all of the data alone: no database changes under it.
            return;
        }
        final String key = keyOf(database);
        if (key.equals(alone) || shared.containsKey(key)) {
            return;
        }
        final ReentrantReadWriteLock lock = lockOf(key);
        if (refusal != null) {
            // It holds a database alone and waits for nothing: a database another request holds alone is refused.
            if (!lock.readLock().tryLock()) {
                refusal.refused();
                return;
            }
            // Taken past a statement queued to take the database alone, which was passed over once more (see
            // EngineWaitingTurn) - as where the request shares the database past the statements that wait, below.
            dataLock.turn().passed(lock);
            shared.put(key, lock);
            return;
        }
        if (dataLock.shares()) {
            // It holds the data shared: it takes the database past the statements that wait for it, which wait for
            // the data after it, and never queues behind one (see sharePast).
            sharePast(lock);
            dataLock.turn().passed(lock);
        } else if (shared.isEmpty()) {
            // Its first: it waits its turn behind a statement that waits to take the database alone, so that the
            // requests that read a database one after another do not keep such a statement out for good.
            lock.readLock().lock();
        } else {
            // One more, while it shares another: taken past the statements that wait. Two requests that each shared
            // one database and waited behind such a statement for the other's would wait for good.
            sharePast(lock);
            dataLock.turn().passed(lock);
        }
        shared.put(key, lock);
    }

    /**
     * Shares a database past the statements queued to take it alone, for a request that holds something already: a
     * database, or the data. It never queues behind such a statement - one queued there waits for this request's
     * database or data, and this request would wait for it - and waits only while one holds the database: on its way
     * in, which lets it go at once when the data or a database is shared (see
     * {@link EngineScriptedLocks#aloneInDatabase}), or sharing the data for as long as its statement runs (see
     * {@link EngineScriptedLocks#aloneInDatabaseSharingData}), which waits for nothing meanwhile.
     *
     * <p>It tries again after a wait that doubles from try to try up to a millisecond: the first is over in a few
     * tries, and the thread does not spin for as long as the second runs. An interrupt does not end the wait, nor
     * make it a spin: the flag is taken down for the wait and set again after it.
     *
     * @param lock the database's lock
     */
    private static void sharePast(final ReentrantReadWriteLock lock) {
        if (lock.readLock().tryLock()) {
            return;
        }
        long wait = PAST_WAIT_NANOS;
        boolean interrupted = false;
        try {
            do {
                LockSupport.parkNanos(wait);
                // A thread whose flag is set does not park at all.
                interrupted = Thread.interrupted() || interrupted;
                wait = Math.min(wait << 1, LONGEST_PAST_WAIT_NANOS);
            } while (!lock.readLock().tryLock());
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Lets a statement that waits to take a database alone in, between two statements of the request: every
     * database the request shares that one waits for is let go. A request that waits its turn lets go of every
     * database it shares first and waits for one of them only, behind those that wait, sharing the rest again when
     * it next reads them: one that waited for a database while it shared another could wait for a statement that
     * waits for its own. A request that holds the data shares them again when it next reads them.
     *
     * @param again whether the request waits its turn to share the databases again
     */
    void yieldToWaiting(final boolean again) {
        if (shared.isEmpty()) {
            return;
        }
        List<String> wanted = null;
        for (final Map.Entry<String, ReentrantReadWriteLock> held : shared.entrySet()) {
            if (held.getValue().hasQueuedThreads()) {
                if (wanted == null) {
                    wanted = new ArrayList<String>();
                }
                wanted.add(held.getKey());
            }
        }
        if (wanted == null) {
            return;
        }
        if (!again) {
            for (final String key : wanted) {
                shared.remove(key).readLock().unlock();
            }
            return;
        }
        final String first = wanted.get(0);
        final ReentrantReadWriteLock turn = shared.get(first);
        releaseShared();
        turn.readLock().lock();
        shared.put(first, turn);
    }

    /** Lets go of every database the request shares. */
    void releaseShared() {
        for (final ReentrantReadWriteLock lock : shared.values()) {
            lock.readLock().unlock();
        }
        shared.clear();
    }

    /**
     * Takes a database alone, waiting for the requests that share it. The request shares no database meanwhile: one
     * that waited for a database while it held another could wait for a request that waits for it.
     *
     * @param database the database's name
     */
    void takeAlone(final String database) {
        releaseShared();
        final String key = keyOf(database);
        final ReentrantReadWriteLock lock = lockOf(key);
        lock.writeLock().lock();
        alone = key;
        aloneLock = lock;
    }

    /**
     * Takes a database alone where no request shares it or holds it now, without waiting.
     *
     * @param database the database's name
     * @return whether the request holds it alone now
     */
    boolean tryAlone(final String database) {
        releaseShared();
        final String key = keyOf(database);
        final ReentrantReadWriteLock lock = lockOf(key);
        if (!lock.writeLock().tryLock()) {
            return false;
        }
        // A statement queued to take the database alone was passed over (see EngineWaitingTurn).
        dataLock.turn().passed(lock);
        alone = key;
        aloneLock = lock;
        return true;
    }

    /**
     * Takes a database alone and all of the data alone. Neither is held while the request waits for the other: a
     * statement that shares the database may wait for the data, and one that holds the data may be about to read
     * the database. It waits for each in turn, holding nothing, and takes the other where that is free. The
     * requests that arrive while it waits for the one can take the other, and a request that holds something takes
     * the one it is queued for past it: passed over so a few times, it has the turn that arriving requests stand
     * behind (see {@link EngineWaitingTurn}), and gives it up once it holds both.
     *
     * @param database the database's name
     */
    void takeWithAllData(final String database) {
        final EngineWaitingTurn turn = dataLock.turn();
        final EnginePassedOver statement = turn.begin();
        try {
            while (true) {
                takeAlone(database, statement);
                if (dataLock.tryTakeAll()) {
                    return;
                }
                releaseAlone();
                dataLock.takeAll(statement);
                if (tryAlone(database)) {
                    return;
                }
                dataLock.releaseAll();
                turn.passedOver(statement);
            }
        } finally {
            turn.done(statement);
        }
    }

    /**
     * {@link #takeAlone} for a statement that waits for the data with the database: it stands behind the statements
     * that have the turn before it, holding nothing they wait for, and a request that shares the database past it
     * while it is queued counts as passing it over (see {@link EngineWaitingTurn}).
     */
    private void takeAlone(final String database, final EnginePassedOver statement) {
        releaseShared();
        if (alone == null && !dataLock.shares() && !dataLock.holdsAll()) {
            dataLock.turn().standBehindEarlier(statement);
        }
        final ReentrantReadWriteLock lock = lockOf(keyOf(database));
        statement.queuesFor(lock);
        try {
            takeAlone(database);
        } finally {
            statement.queuesFor(null);
        }
    }

    /**
     * Takes a database alone and shares the data, the same way: holding the database, it shares the data past a
     * request that waits to take it alone - one that waits behind such a request waits for every request that shares
     * the data, and one of those may wait for this database.
     *
     * @param database the database's name
     */
    void takeSharingData(final String database) {
        final EngineWaitingTurn turn = dataLock.turn();
        final EnginePassedOver statement = turn.begin();
        try {
            while (true) {
                takeAlone(database, statement);
                if (dataLock.tryShare()) {
                    return;
                }
                releaseAlone();
                dataLock.share();
                if (tryAlone(database)) {
                    return;
                }
                dataLock.unshare();
                turn.passedOver(statement);
            }
        } finally {
            turn.done(statement);
        }
    }

    /**
     * Has the request refuse to wait for a database another request holds alone (see {@link LocalRefusal}), or
     * wait again.
     *
     * @param refusal what it does instead of waiting, or null
     */
    void refuseFurther(final LocalRefusal refusal) {
        this.refusal = refusal;
    }

    /**
     * What the request does instead of waiting for a database.
     *
     * @return the refusal, or null where it waits
     */
    LocalRefusal refusal() {
        return refusal;
    }

    /** Lets go of the database the request holds alone, if it holds one. */
    void releaseAlone() {
        if (aloneLock != null) {
            aloneLock.writeLock().unlock();
            aloneLock = null;
            alone = null;
        }
    }

    /**
     * The database the request holds alone.
     *
     * @return its folded name, or null
     */
    String alone() {
        return alone;
    }

    /** Lets go of everything, as the request ends. */
    void releaseAll() {
        try {
            releaseAlone();
        } finally {
            releaseShared();
        }
    }
}
