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

import dev.frostlake.storage.RowReader;
import dev.frostlake.storage.RowReads;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.transaction.RowsToHold;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The lock on a shared engine's data: the tables' rows, and whatever of the catalog a request that holds the data
 * relies on. It is one lock over everything and, under it, one for the rows of each table (see
 * {@code TableStorage#rowsLock}).
 *
 * <p>A request that holds the data still while it reads shares the lock over everything, and the rows of each
 * table it reads from its first read of it. A statement that changes the catalog, or of which it is not known
 * beforehand what it reaches, takes the lock over everything alone, as every statement that changed anything once
 * did. A statement that computed its changes beside others, and a commit of a transaction that holds rows only,
 * shares the lock over everything and takes alone the rows of the tables it changes - and shares those of the tables
 * it read, or reads to commit - so two of them wait for each other only where they meet in a table, and a request
 * that reads waits only for the statements that change what it reads.
 *
 * <p>The rows of several tables are taken all at once or not at all: a statement waits for one of them holding
 * none, and takes the others where they are free. So a thread that holds a table's rows alone waits for no
 * other's - but for a table it had not named, and then not for good - and one that shares some and waits for more waits only for a statement that is on its way.
 */
final class EngineDataLock implements RowReader {

    /** How often a statement that held some tables' rows alone read rows of a table it had not named. */
    private static final AtomicLong UNNAMED_READS = new AtomicLong();

    /** How often a statement took the rows of the tables it named, rather than all of the data. */
    private static final AtomicLong ROW_TAKES = new AtomicLong();

    /** How long a statement that holds rows alone waits for the rows of a table it had not named. */
    private static final long UNNAMED_PATIENCE_MILLIS = 60_000L;

    private final ReentrantReadWriteLock all;

    private volatile long unnamedPatienceMillis = UNNAMED_PATIENCE_MILLIS;

    /** Whether statements take the rows of single tables: otherwise this is the lock over everything alone. */
    private final boolean byDatabase;

    /** What each thread that shares the lock over everything holds of the tables' rows. */
    private final ThreadLocal<EngineRowHolds> holds = new ThreadLocal<EngineRowHolds>();

    /** The turn of a statement that was passed over for a database and the data. */
    private final EngineWaitingTurn turn = new EngineWaitingTurn();

    /**
     * @param all        the lock over everything
     * @param byDatabase whether statements take the rows of single tables
     */
    EngineDataLock(final ReentrantReadWriteLock all, final boolean byDatabase) {
        this.all = all;
        this.byDatabase = byDatabase;
    }

    /**
     * How long a statement that holds rows alone waits for a table's it had not named, before it fails.
     *
     * @param millis the milliseconds
     */
    void waitForUnnamed(final long millis) {
        unnamedPatienceMillis = millis;
    }

    /**
     * How often, on every engine of the process, a statement took the rows of the tables it named rather than all
     * of the data.
     *
     * @return the count
     */
    static long rowTakes() {
        return ROW_TAKES.get();
    }

    /**
     * How often, on every engine of the process, a statement that held some tables' rows alone read rows of a table
     * it had not named beforehand.
     *
     * @return the count
     */
    static long unnamedReads() {
        return UNNAMED_READS.get();
    }

    /**
     * Whether statements take the rows of single tables on this engine.
     *
     * @return false where every statement that applies changes takes all of the data
     */
    boolean byDatabase() {
        return byDatabase;
    }

    /**
     * The turn a statement takes that was passed over for a database and the data, time and again, by the requests
     * that arrived meanwhile.
     *
     * @return the engine's one
     */
    EngineWaitingTurn turn() {
        return turn;
    }

    /** Shares all of the data: nothing of the catalog changes, and no rows the thread goes on to read. */
    void share() {
        all.readLock().lock();
        bindRows();
    }

    /**
     * Shares all of the data where no request holds it alone now, without waiting - past a request that waits to
     * take it alone.
     *
     * @return whether the thread shares it now
     */
    boolean tryShare() {
        if (!all.readLock().tryLock()) {
            return false;
        }
        // A statement queued to take the data alone was passed over (see EngineWaitingTurn).
        turn.passed(all);
        bindRows();
        return true;
    }

    /** What the thread holds of the tables' rows begins with its first share of the data. */
    private void bindRows() {
        if (byDatabase && all.getReadHoldCount() == 1) {
            final EngineRowHolds held = new EngineRowHolds();
            held.displaced = RowReads.bind(this);
            holds.set(held);
        }
    }

    /**
     * How many times the calling thread shares the data.
     *
     * @return its read holds of the lock over everything
     */
    int sharesHeld() {
        return all.getReadHoldCount();
    }

    /**
     * Has the calling thread, which shares the data, refuse to wait for a table's rows another request holds (see
     * {@link LocalRefusal}), or wait its turn again.
     *
     * @param refusal what it does instead of waiting, or null
     */
    void refuseFurther(final LocalRefusal refusal) {
        final EngineRowHolds held = holds.get();
        if (held != null) {
            held.refusal = refusal;
        }
    }

    /** Lets go of what {@link #share} took, and with the last of it the rows of every table read meanwhile. */
    void unshare() {
        if (byDatabase && all.getReadHoldCount() == 1) {
            final EngineRowHolds held = holds.get();
            if (held != null) {
                held.releaseAlone();
                held.releaseShared();
                RowReads.restore(held.displaced);
                holds.remove();
            }
        }
        all.readLock().unlock();
    }

    /** Takes all of the data alone. */
    void takeAll() {
        all.writeLock().lock();
    }

    /**
     * Takes all of the data alone, for a statement that waits for a database with it: a request that shares the
     * data past it meanwhile counts as passing it over (see {@link EngineWaitingTurn}).
     *
     * @param statement the statement, as the turn knows it
     */
    void takeAll(final EnginePassedOver statement) {
        statement.queuesFor(all);
        try {
            all.writeLock().lock();
        } finally {
            statement.queuesFor(null);
        }
    }

    /**
     * Takes all of the data alone where no request holds any of it now, without waiting.
     *
     * @return whether the thread holds all of it now
     */
    boolean tryTakeAll() {
        return all.writeLock().tryLock();
    }

    /** Lets go of what {@link #takeAll} or {@link #tryTakeAll} took. */
    void releaseAll() {
        all.writeLock().unlock();
    }

    /**
     * Whether the calling thread holds all of the data alone.
     *
     * @return true while no other request reads or changes any of it
     */
    boolean holdsAll() {
        return all.isWriteLockedByCurrentThread();
    }

    /**
     * Whether the calling thread shares the data, with or without rows of its own under it.
     *
     * @return true while nothing of the catalog changes under the thread
     */
    boolean shares() {
        return all.getReadHoldCount() > 0;
    }

    /**
     * Whether a request waits for the lock over everything.
     *
     * @return true where one may
     */
    boolean hasQueuedThreads() {
        return all.hasQueuedThreads();
    }

    /**
     * Takes the rows of some tables alone and shares those of others, sharing the lock over everything: for a
     * statement that applies changes to the first and read the second, or reads them to commit, and reaches nothing
     * else. The calling
     * thread shares none of the data yet. Which tables it changes is asked once it shares the data, when no table
     * changes its place; where the answer is that it reaches more than tables' rows, it takes all of the data.
     *
     * @param rows what tells the tables it changes
     * @param read the tables it read
     * @return whether it holds those tables' rows, rather than all of the data
     */
    boolean take(final RowsToHold rows, final Set<RowsLocked> read) {
        share();
        Set<RowsLocked> written = null;
        final Set<RowsLocked> shared = Collections.newSetFromMap(new IdentityHashMap<RowsLocked, Boolean>());
        boolean told = false;
        try {
            written = rows.written();
            if (written != null) {
                shared.addAll(read);
                shared.addAll(rows.readToCommit());
            }
            told = true;
        } finally {
            if (!told) {
                unshare();
            }
        }
        if (written == null) {
            unshare();
            takeAll();
            return false;
        }
        ROW_TAKES.incrementAndGet();
        final EngineRowHolds held = holds.get();
        final List<RowsLocked> tables = new ArrayList<RowsLocked>(written);
        final int alone = tables.size();
        for (final RowsLocked table : shared) {
            if (!written.contains(table)) {
                tables.add(table);
            }
        }
        final int count = tables.size();
        if (count == 0) {
            return true;
        }
        // It waits for one of them holding none, and takes the others where they are free: where one is not, it
        // lets all go and waits for that one. Every statement begins with the same one of the tables it shares with
        // another, so two that meet in several wait for one table in turn rather than each take one and let it go
        // for the other's, time and again.
        int awaited = 0;
        for (int i = 1; i < count; i++) {
            if (System.identityHashCode(tables.get(i)) < System.identityHashCode(tables.get(awaited))) {
                awaited = i;
            }
        }
        while (true) {
            if (awaited < alone) {
                tables.get(awaited).rowsLock().writeLock().lock();
            } else {
                tables.get(awaited).rowsLock().readLock().lock();
            }
            int refused = -1;
            for (int i = 0; i < count && refused < 0; i++) {
                if (i != awaited && !(i < alone ? tables.get(i).rowsLock().writeLock().tryLock()
                        : tables.get(i).rowsLock().readLock().tryLock())) {
                    refused = i;
                }
            }
            if (refused < 0) {
                break;
            }
            for (int i = 0; i < count; i++) {
                if (i == awaited || i < refused) {
                    if (i < alone) {
                        tables.get(i).rowsLock().writeLock().unlock();
                    } else {
                        tables.get(i).rowsLock().readLock().unlock();
                    }
                }
            }
            awaited = refused;
        }
        for (int i = 0; i < count; i++) {
            if (i < alone) {
                held.alone.add(tables.get(i));
            } else {
                held.shared.add(tables.get(i));
            }
        }
        return true;
    }

    /** Lets go of what {@link #take} took. */
    void release() {
        unshare();
    }

    @Override
    public void readingRows(final RowsLocked table) {
        if (all.isWriteLockedByCurrentThread()) {
            return;
        }
        final EngineRowHolds held = holds.get();
        if (held == null || held.alone.contains(table) || held.shared.contains(table)) {
            return;
        }
        final ReentrantReadWriteLock lock = table.rowsLock();
        if (held.refusal != null) {
            // It holds a database alone and waits for nothing: rows another request holds are refused.
            if (!lock.readLock().tryLock()) {
                held.refusal.refused();
                return;
            }
            held.shared.add(table);
            return;
        }
        if (held.shared.isEmpty() && held.alone.isEmpty()) {
            // Its first: it waits its turn behind a statement that waits to change the table's rows.
            lock.readLock().lock();
        } else {
            if (!held.alone.isEmpty()) {
                UNNAMED_READS.incrementAndGet();
            }
            if (!lock.readLock().tryLock()) {
                // One more, while it holds another: taken past the statements that wait, where none holds the
                // rows now. Two threads that each held one table and waited behind such a statement for the
                // other's would wait for good.
                if (held.alone.isEmpty()) {
                    lock.readLock().lock();
                } else {
                    awaitUnnamed(lock);
                }
            }
        }
        held.shared.add(table);
    }

    /**
     * Waits for the rows of a table a statement that holds others alone had not named. The thread that holds them may
     * be waiting for this statement's, so the statement fails rather than wait for good.
     */
    private void awaitUnnamed(final ReentrantReadWriteLock lock) {
        boolean taken = false;
        try {
            taken = lock.readLock().tryLock(unnamedPatienceMillis, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException interruption) {
            Thread.currentThread().interrupt();
        }
        if (!taken) {
            throw new IllegalStateException("The rows of a table the statement reads are held by another statement, "
                + "which may be waiting for this one.");
        }
    }
}
