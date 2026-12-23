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

import dev.frostlake.executor.CatalogReadings;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The turn a statement takes that was passed over for a database and the data: who stands behind it, who goes on,
 * and what a request that runs several statements lets go of for it between two of them.
 */
public class EngineWaitingTurnTest {

    private ReentrantReadWriteLock engineLock;
    private ReentrantReadWriteLock dataLock;
    private ConcurrentHashMap<String, ReentrantReadWriteLock> databaseLocks;
    private EngineDataLock data;
    private EngineWaitingTurn turn;

    /** Every holder a test made, let go as the test ends however it went. */
    private final List<ScriptedHolder> holders = new ArrayList<ScriptedHolder>();

    @BeforeEach
    public void setUp() {
        engineLock = new ReentrantReadWriteLock();
        dataLock = new ReentrantReadWriteLock();
        databaseLocks = new ConcurrentHashMap<String, ReentrantReadWriteLock>();
        data = new EngineDataLock(dataLock, false);
        turn = data.turn();
    }

    @AfterEach
    public void tearDown() {
        for (final ScriptedHolder holder : holders) {
            holder.letGo();
        }
    }

    private ScriptedHolder started(final ScriptedHolder holder) {
        holders.add(holder);
        return holder.start();
    }

    /** Passes a statement over until it has the turn. */
    private void giveTheTurnTo(final EnginePassedOver statement) {
        for (int i = 0; i < EngineWaitingTurn.PATIENCE; i++) {
            turn.passedOver(statement);
        }
    }

    /** A statement that shares the engine and was passed over until it had the turn. */
    private ScriptedHolder statementWithTheTurn(final String name) {
        return started(new ScriptedHolder(name) {
            @Override
            protected void come() {
                engineLock.readLock().lock();
                try {
                    final EnginePassedOver statement = turn.begin();
                    try {
                        giveTheTurnTo(statement);
                        // As it does before it next waits for its database.
                        turn.standBehindEarlier(statement);
                        held();
                    } finally {
                        turn.done(statement);
                    }
                } finally {
                    engineLock.readLock().unlock();
                }
            }
        });
    }

    @Test
    public void aRequestThatHoldsNothingOfTheEngineStandsBehindUntilTheTurnIsGivenUp() throws InterruptedException {
        final ScriptedHolder first = statementWithTheTurn("the statement with the turn");
        first.awaitHolding();
        assertTrue(turn.taken());
        final ScriptedHolder arriving = started(new ScriptedHolder("an arriving request") {
            @Override
            protected void come() {
                turn.standBehind(engineLock);
                engineLock.readLock().lock();
                try {
                    held();
                } finally {
                    engineLock.readLock().unlock();
                }
            }
        });
        BlockedThread.await(arriving.thread(), EngineWaitingTurn.class, "standBehind", null);
        assertFalse(arriving.holds());
        first.end();
        arriving.awaitHolding();
        assertFalse(turn.taken());
        arriving.end();
    }

    @Test
    public void aThreadThatSharesTheEngineGoesOn() throws InterruptedException {
        final ScriptedHolder first = statementWithTheTurn("the statement with the turn");
        first.awaitHolding();
        // It may hold a database, or the data, that the statement with the turn waits for.
        final ScriptedHolder inside = started(new ScriptedHolder("a request that shares the engine") {
            @Override
            protected void come() {
                engineLock.readLock().lock();
                try {
                    turn.standBehind(engineLock);
                    held();
                } finally {
                    engineLock.readLock().unlock();
                }
            }
        });
        inside.awaitHolding();
        assertTrue(turn.taken(), "it went on while the turn was held");
        inside.end();
        first.end();
    }

    @Test
    public void aThreadThatHoldsTheEngineAloneGoesOn() {
        // No statement shares the engine then, so none holds the turn: the thread never waits for itself.
        engineLock.writeLock().lock();
        try {
            turn.standBehind(engineLock);
        } finally {
            engineLock.writeLock().unlock();
        }
        assertFalse(turn.taken());
    }

    @Test
    public void aSecondStatementThatWasPassedOverStandsBehindTheFirst() throws InterruptedException {
        final ScriptedHolder first = statementWithTheTurn("the statement with the turn");
        first.awaitHolding();
        final ScriptedHolder second = statementWithTheTurn("a second statement");
        BlockedThread.await(second.thread(), EngineWaitingTurn.class, "standBehindEarlier", null);
        assertFalse(second.holds());
        first.end();
        second.awaitHolding();
        assertTrue(turn.taken(), "the second has it now");
        second.end();
        assertFalse(turn.taken());
    }

    @Test
    public void aStatementThatWasNotPassedOverStandsBehindOneThatHasTheTurn() throws InterruptedException {
        final ScriptedHolder first = statementWithTheTurn("the statement with the turn");
        first.awaitHolding();
        final ScriptedHolder other = started(new ScriptedHolder("a statement that begins to wait") {
            @Override
            protected void come() {
                engineLock.readLock().lock();
                try {
                    final EnginePassedOver statement = turn.begin();
                    try {
                        turn.standBehindEarlier(statement);
                        held();
                    } finally {
                        turn.done(statement);
                    }
                } finally {
                    engineLock.readLock().unlock();
                }
            }
        });
        BlockedThread.await(other.thread(), EngineWaitingTurn.class, "standBehindEarlier", null);
        first.end();
        other.awaitHolding();
        assertFalse(turn.taken(), "it has no turn of its own");
        other.end();
    }

    @Test
    public void aStatementIsPassedOverAFewTimesBeforeItHasTheTurn() {
        final EnginePassedOver statement = turn.begin();
        for (int i = 1; i < EngineWaitingTurn.PATIENCE; i++) {
            turn.passedOver(statement);
            assertFalse(turn.taken(), "passed over " + i + " times");
        }
        turn.passedOver(statement);
        assertTrue(turn.taken());
        turn.passedOver(statement);
        turn.done(statement);
        assertFalse(turn.taken(), "it had the turn once, however often it was passed over after");
    }

    @Test
    public void aStatementThatHasWhatItWaitedForIsGivenNoTurn() {
        final EnginePassedOver statement = turn.begin();
        turn.done(statement);
        // A request that passed it a moment before it had its locks says so only now.
        giveTheTurnTo(statement);
        assertFalse(turn.taken(), "a turn nobody would give up");
    }

    @Test
    public void onlyTheStatementsQueuedForTheLockTakenArePassedOver() {
        final EnginePassedOver queued = turn.begin();
        final EnginePassedOver elsewhere = turn.begin();
        final EnginePassedOver notQueued = turn.begin();
        queued.queuesFor(dataLock);
        elsewhere.queuesFor(engineLock);
        for (int i = 0; i < EngineWaitingTurn.PATIENCE; i++) {
            turn.passed(dataLock);
        }
        assertTrue(turn.taken(), "the statement queued for the lock has the turn");
        turn.done(queued);
        assertFalse(turn.taken(), "the others were not passed over");
        turn.done(elsewhere);
        turn.done(notQueued);
    }

    /** A statement of a block that holds a database of its own alone and shares the data for as long as it runs. */
    private ScriptedHolder statementHoldingItsDatabase(final String database) {
        return started(new ScriptedHolder("a statement that holds " + database) {
            @Override
            protected void come() {
                final EngineDatabaseHolds own = new EngineDatabaseHolds(engineLock, data, databaseLocks);
                engineLock.readLock().lock();
                try {
                    own.takeSharingData(database);
                    try {
                        held();
                    } finally {
                        data.unshare();
                        own.releaseAll();
                    }
                } finally {
                    engineLock.readLock().unlock();
                }
            }
        });
    }

    /**
     * A statement queued to take the data alone, its database free: each statement that holds another database
     * shares the data past it before the one before it ends, so the data is never free. Passed so a few times, it
     * has the turn; the next such statement stands behind it, and it is in once the last of the others has ended.
     */
    @Test
    public void aStatementQueuedForTheDataIsPassedByOnlyAFewStatementsThatShareItHoldingADatabase()
            throws InterruptedException {
        final int rounds = 40;
        ScriptedHolder sharing = statementHoldingItsDatabase("d100");
        sharing.awaitHolding();
        final ScriptedHolder local = started(new ScriptedHolder("the statement local to d1") {
            @Override
            protected void come() {
                final EngineDatabaseHolds own = new EngineDatabaseHolds(engineLock, data, databaseLocks);
                engineLock.readLock().lock();
                try {
                    own.takeWithAllData("d1");
                    try {
                        held();
                    } finally {
                        data.releaseAll();
                        own.releaseAll();
                    }
                } finally {
                    engineLock.readLock().unlock();
                }
            }
        });
        BlockedThread.await(local.thread(), EngineDataLock.class, "takeAll", null);
        int passed = 0;
        while (!turn.taken() && passed < rounds) {
            final ScriptedHolder next = statementHoldingItsDatabase("d" + (101 + passed));
            next.awaitHolding();
            sharing.end();
            sharing = next;
            passed++;
            assertFalse(local.holds(), "the data was never free");
        }
        assertTrue(turn.taken(), "the statement was passed " + passed + " times, for as long as others kept coming");
        assertEquals(EngineWaitingTurn.PATIENCE, passed, "how often it was passed before it had the turn");
        final ScriptedHolder late = statementHoldingItsDatabase("d200");
        BlockedThread.await(late.thread(), EngineWaitingTurn.class, "standBehindEarlier", null);
        sharing.end();
        local.awaitHolding();
        assertFalse(turn.taken());
        assertFalse(late.holds(), "a statement that came after the turn was taken went first");
        local.end();
        late.awaitHolding();
        late.end();
        assertEquals(0, engineLock.getReadLockCount());
        assertEquals(0, dataLock.getReadLockCount());
        assertFalse(dataLock.isWriteLocked());
    }

    /**
     * A request that runs several statements shares the engine, a database and - while it reads - the data. Between
     * two statements, where a statement holds the turn, it lets all of it go and stands behind; it shares the engine
     * again, and the data it held, once the turn is given up.
     */
    private void letsGoBetweenTwoStatements(final boolean rests) throws InterruptedException {
        final EngineDatabaseHolds databases = new EngineDatabaseHolds(engineLock, data, databaseLocks);
        final EngineScriptedLocks locks = new EngineScriptedLocks(engineLock, data, new CatalogReadings(engineLock),
            databases);
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch between = new CountDownLatch(1);
        final ScriptedHolder request = started(new ScriptedHolder("a request of several statements") {
            @Override
            protected void come() {
                // Its front end took the engine and the data shared.
                engineLock.readLock().lock();
                data.share();
                if (rests) {
                    locks.rest();
                }
                databases.reading("d1");
                reading.countDown();
                try {
                    BoundedWait.await(between);
                } catch (final InterruptedException interruption) {
                    Thread.currentThread().interrupt();
                }
                locks.yieldToWaiting();
                try {
                    held();
                } finally {
                    locks.release();
                }
            }
        });
        BoundedWait.await(reading);
        assertEquals(1, databaseLocks.get("D1").getReadLockCount(), "the request shares the database it read");
        // A statement that was passed over shares the engine and has the turn.
        engineLock.readLock().lock();
        try {
            final EnginePassedOver statement = turn.begin();
            try {
                giveTheTurnTo(statement);
                between.countDown();
                BlockedThread.await(request.thread(), EngineWaitingTurn.class, "standBehind", null);
                assertEquals(1, engineLock.getReadLockCount(), "only the statement with the turn shares the engine");
                assertEquals(0, dataLock.getReadLockCount(), "the request lets the data go");
                assertEquals(0, databaseLocks.get("D1").getReadLockCount(), "the request lets its database go");
                assertFalse(request.holds());
            } finally {
                turn.done(statement);
            }
            request.awaitHolding();
            assertEquals(2, engineLock.getReadLockCount(), "the request shares the engine again");
            assertEquals(rests ? 0 : 1, dataLock.getReadLockCount(), "and the data, where it held it");
            request.end();
        } finally {
            engineLock.readLock().unlock();
        }
        assertEquals(0, engineLock.getReadLockCount());
        assertEquals(0, dataLock.getReadLockCount());
    }

    @Test
    public void aRestingRequestLetsEverythingGoForTheTurnBetweenTwoStatements() throws InterruptedException {
        letsGoBetweenTwoStatements(true);
    }

    @Test
    public void aRequestThatHoldsTheDataLetsEverythingGoForTheTurnBetweenTwoStatements()
            throws InterruptedException {
        letsGoBetweenTwoStatements(false);
    }

    @Test
    public void aRequestKeepsWhatItHoldsBetweenTwoStatementsWhereNoStatementHasTheTurn() {
        final EngineDatabaseHolds databases = new EngineDatabaseHolds(engineLock, data, databaseLocks);
        final EngineScriptedLocks locks = new EngineScriptedLocks(engineLock, data, new CatalogReadings(engineLock),
            databases);
        engineLock.readLock().lock();
        data.share();
        databases.reading("d1");
        locks.yieldToWaiting();
        assertEquals(1, engineLock.getReadHoldCount());
        assertEquals(1, dataLock.getReadHoldCount());
        assertEquals(1, databaseLocks.get("D1").getReadHoldCount());
        locks.release();
        assertEquals(0, engineLock.getReadLockCount());
    }
}
