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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The turn of a statement that was passed over. A statement that takes one database alone, and the data with it,
 * waits for each of the two in turn and holds neither meanwhile (see {@link EngineDatabaseHolds#takeWithAllData}).
 * So it can be passed over for as long as requests keep arriving: one that arrives while it waits for the one takes
 * the other, and a request that holds something already takes the lock the statement is queued for past it, where
 * it may not queue behind it (see {@link EngineDatabaseHolds#reading}).
 *
 * <p>A statement that was passed over {@link #PATIENCE} times has the turn - it takes it itself where it found its
 * database or the data taken once more, and the request that passes it for the last time gives it to it. From then
 * on a request that holds nothing of the engine stands behind it, where it would have gone on to share the engine,
 * as it stands behind a statement that waits to take the engine alone. What the statement still waits for is held
 * by the statements that were running when it got the turn, each of which ends; a request that runs several
 * statements lets go between two of them and stands behind as well (see {@link EngineScriptedLocks#yieldToWaiting}).
 * The statement gives the turn up once it holds its database and the data.
 *
 * <p>Statements that have the turn go one after the other, in the order they got it: a later one, and one that has
 * not got it, stands behind the earlier ones before it next waits for its database, so two of them do not go on
 * taking the database and the data from each other.
 *
 * <p>What keeps it from closing a ring of waits: a request stands behind the turn only while it holds nothing of
 * the engine - no lock of it, and so none of its data and no database, which are taken after it - and a statement
 * stands behind an earlier one sharing the engine and holding nothing else. The earliest statement with the turn
 * stands behind nobody; it waits for a database and the data, which none of those hold, and it shared the engine
 * before it came to wait, so it never waits for the engine. Nothing is waited for holding this class's own lock.
 */
final class EngineWaitingTurn {

    /** How often a statement is passed over before it has the turn. */
    static final int PATIENCE = 3;

    /** The statements that wait for a database and the data now: walked by the requests that pass one. */
    private final CopyOnWriteArrayList<EnginePassedOver> waiting = new CopyOnWriteArrayList<EnginePassedOver>();

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition givenUp = lock.newCondition();

    /** The statements that have the turn, earliest first. Guarded by the lock. */
    private final List<EnginePassedOver> holders = new ArrayList<EnginePassedOver>();

    /** How many statements have the turn: what a request reads before it shares the engine. */
    private volatile int held;

    /**
     * A statement sets out to wait for a database and the data.
     *
     * @return what to count its being passed over on, to hand to {@link #done}
     */
    EnginePassedOver begin() {
        final EnginePassedOver statement = new EnginePassedOver();
        waiting.add(statement);
        return statement;
    }

    /**
     * A statement found its database, or the data, taken again after it had waited for the other: it was passed
     * over once more, and has the turn from the time that makes {@link #PATIENCE}.
     *
     * @param statement the statement
     */
    void passedOver(final EnginePassedOver statement) {
        if (statement.passedOver() == PATIENCE) {
            lock.lock();
            try {
                // Not one that has what it waited for by now: it would never give the turn up.
                if (!statement.isOver()) {
                    holders.add(statement);
                    held = holders.size();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * The calling thread took a lock past the threads queued for it: each statement queued there was passed over
     * once more.
     *
     * @param taken the lock
     */
    void passed(final Object taken) {
        if (waiting.isEmpty()) {
            return;
        }
        for (final EnginePassedOver statement : waiting) {
            if (statement.isQueuedFor(taken)) {
                passedOver(statement);
            }
        }
    }

    /**
     * A statement holds its database and the data, or gave up: it waits no more, and gives up the turn if it has
     * it.
     *
     * @param statement what {@link #begin} answered
     */
    void done(final EnginePassedOver statement) {
        waiting.remove(statement);
        lock.lock();
        try {
            // Under the lock: a request that passed the statement a moment ago may be giving it the turn.
            statement.over();
            if (holders.remove(statement)) {
                held = holders.size();
                givenUp.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Whether a statement has the turn.
     *
     * @return true while arriving requests stand behind one
     */
    boolean taken() {
        return held > 0;
    }

    /**
     * Waits while a statement has the turn, for a request that is about to share the engine. A thread that holds
     * the engine already, shared or alone, goes on: it may hold what the statement waits for.
     *
     * @param engineLock the engine's lock
     */
    void standBehind(final ReentrantReadWriteLock engineLock) {
        if (held == 0 || engineLock.getReadHoldCount() > 0 || engineLock.isWriteLockedByCurrentThread()) {
            return;
        }
        lock.lock();
        try {
            while (!holders.isEmpty()) {
                givenUp.awaitUninterruptibly();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits while a statement has the turn that got it before this one, or while any has it where this one has
     * not: for a statement that is about to wait for its database again. The calling thread shares the engine and
     * holds none of its data and no database.
     *
     * @param statement the statement
     */
    void standBehindEarlier(final EnginePassedOver statement) {
        if (held == 0) {
            return;
        }
        lock.lock();
        try {
            while (!holders.isEmpty() && holders.get(0) != statement) {
                givenUp.awaitUninterruptibly();
            }
        } finally {
            lock.unlock();
        }
    }
}
