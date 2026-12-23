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
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.transaction.OptimisticReadGate;
import dev.frostlake.transaction.OptimisticWriteGate;
import dev.frostlake.transaction.ScriptedLocks;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A statement that takes one database alone, and the data with it, waits for each in turn and holds neither
 * meanwhile: a request that arrives while it waits for the one takes the other. Each test here has requests arrive
 * exactly so, one for each side in every round, for as long as the statement is not in. Passed over a few times,
 * the statement takes the turn, the requests that arrive from then on stand behind it, and it is in as soon as the
 * last statement that was running has ended.
 */
public class DatabaseLocalStatementPassedOverTest {

    /** Far more rounds than a statement is passed over for. */
    private static final int ROUNDS = 40;

    private DatabaseEngine engine;
    private EngineAccess access;

    /** Every holder a test made, let go as the test ends so that the engine can shut down however it went. */
    private final List<ScriptedHolder> holders = new ArrayList<ScriptedHolder>();

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new DatabaseEngine(new EngineConfig(properties));
        access = engine.access();
        engine.execute("CREATE DATABASE d1");
        engine.execute("CREATE TABLE d1.public.t (i INT)");
    }

    @AfterEach
    public void tearDown() {
        for (final ScriptedHolder holder : holders) {
            holder.letGo();
        }
        engine.shutdown();
    }

    private ScriptedHolder started(final ScriptedHolder holder) {
        holders.add(holder);
        return holder.start();
    }

    /** A query of the database that reads without the data: it shares the engine and the database. */
    private ScriptedHolder reader(final int number) {
        return started(new ScriptedHolder("reader " + number) {
            @Override
            protected void come() {
                access.run("SELECT i FROM d1.public.t", new SessionContext(), new HeldRequest() {
                    @Override
                    public ExecutionResult run(final boolean readOnly, final OptimisticWriteGate computing,
                                               final ScriptedLocks scripted, final OptimisticReadGate reading) {
                        if (reading == null || reading.holdsData() || access.dataLock().shares()) {
                            throw new IllegalStateException("the query holds the data");
                        }
                        held();
                        return null;
                    }
                });
            }
        });
    }

    /**
     * A request that reads holding the data and comes to read the database: holding something, it shares the
     * database past a statement queued to take it alone.
     */
    private ScriptedHolder readerHoldingData(final int number) {
        return started(new ScriptedHolder("reader holding the data " + number) {
            @Override
            protected void come() {
                access.run("SHOW SCHEMAS IN DATABASE d1", new SessionContext(), new HeldRequest() {
                    @Override
                    public ExecutionResult run(final boolean readOnly, final OptimisticWriteGate computing,
                                               final ScriptedLocks scripted, final OptimisticReadGate reading) {
                        if (!access.dataLock().shares()) {
                            throw new IllegalStateException("the request does not hold the data");
                        }
                        DatabaseReads.reading("d1");
                        held();
                        return null;
                    }
                });
            }
        });
    }

    /** A request that reads holding the data: it shares the engine and the data, and no database. */
    private ScriptedHolder sharer(final int number) {
        return started(new ScriptedHolder("sharer " + number) {
            @Override
            protected void come() {
                access.lockShared();
                try {
                    held();
                } finally {
                    access.unlockShared();
                }
            }
        });
    }

    /** What changes rows and no object: it shares the engine and holds the data alone, and no database. */
    private ScriptedHolder writer(final int number) {
        return started(new ScriptedHolder("writer " + number) {
            @Override
            protected void come() {
                access.lockData();
                try {
                    held();
                } finally {
                    access.unlockData();
                }
            }
        });
    }

    private ScriptedHolder holderOfData(final boolean alone, final int number) {
        return alone ? writer(number) : sharer(number);
    }

    /** A CREATE in the database, sent as a request, at the point where it takes what it holds. */
    private ScriptedHolder createIn(final boolean sharingData) {
        return new ScriptedHolder("the statement local to d1") {
            @Override
            protected void come() {
                access.run("CREATE TABLE d1.public.t2 (i INT)", new SessionContext(), new HeldRequest() {
                    @Override
                    public ExecutionResult run(final boolean readOnly, final OptimisticWriteGate computing,
                                               final ScriptedLocks scripted, final OptimisticReadGate reading) {
                        if (sharingData) {
                            scripted.aloneInDatabaseSharingData("d1");
                        } else {
                            scripted.aloneInDatabase("d1");
                        }
                        held();
                        return null;
                    }
                });
            }
        };
    }

    /**
     * Has a request arrive on each side in every round for as long as the statement has not taken the turn, then
     * one more on each side, which stand behind it; the statement is in once the reader that was running ends.
     *
     * @param local        the statement, not started
     * @param waitsForData the method of the data's lock the statement waits for the data in
     * @param dataAlone    whether the requests that keep the data from it hold the data alone, rather than share it
     */
    private void isPassedOverOnlyAFewTimes(final ScriptedHolder local, final String waitsForData,
                                           final boolean dataAlone) throws InterruptedException {
        final EngineWaitingTurn turn = access.dataLock().turn();
        ScriptedHolder reader = reader(0);
        reader.awaitHolding();
        // The statement begins, and waits for its database behind the reader.
        started(local);
        BlockedThread.await(local.thread(), EngineDatabaseHolds.class, "takeAlone", null);
        ScriptedHolder data = holderOfData(dataAlone, 0);
        data.awaitHolding();
        int passedOver = 0;
        while (!turn.taken() && passedOver < ROUNDS) {
            // The reader ends: the statement has its database, finds the data held, and waits for the data.
            reader.end();
            BlockedThread.await(local.thread(), EngineDataLock.class, waitsForData, null);
            // A reader arrives meanwhile, and has the database.
            reader = reader(passedOver + 1);
            reader.awaitHolding();
            // The data is let go: the statement has it, finds its database shared, and waits for the database.
            data.end();
            BlockedThread.await(local.thread(), EngineDatabaseHolds.class, "takeAlone", null);
            passedOver++;
            if (!turn.taken()) {
                // A request arrives meanwhile, and has the data.
                data = holderOfData(dataAlone, passedOver);
                data.awaitHolding();
            }
        }
        if (!turn.taken()) {
            reader.end();
            data.end();
            local.awaitHolding();
            local.end();
            fail("the statement was passed over " + passedOver + " times, for as long as requests kept arriving");
        }
        assertEquals(EngineWaitingTurn.PATIENCE, passedOver, "how often it was passed over before it took the turn");
        // The requests that arrive now stand behind it, on either side.
        final ScriptedHolder lateReader = reader(passedOver + 1);
        BlockedThread.await(lateReader.thread(), EngineWaitingTurn.class, "standBehind", null);
        final ScriptedHolder lateData = holderOfData(dataAlone, passedOver + 1);
        BlockedThread.await(lateData.thread(), EngineWaitingTurn.class, "standBehind", null);
        assertFalse(local.holds(), "a reader of its database is still running");
        // The last statement that was running ends: the statement has its database and the data.
        reader.end();
        local.awaitHolding();
        assertFalse(turn.taken(), "the turn is given up once the statement holds what it waited for");
        assertFalse(lateReader.holds(), "a reader that arrived after the turn was taken went first");
        assertFalse(lateData.holds(), "a request that arrived after the turn was taken went first");
        local.end();
        lateReader.awaitHolding();
        lateData.awaitHolding();
        lateReader.end();
        lateData.end();
        final ScriptedHolder alone = started(new ScriptedHolder("a request that takes the engine alone") {
            @Override
            protected void come() {
                access.lockAlone();
                try {
                    held();
                } finally {
                    access.unlockAlone();
                }
            }
        });
        alone.awaitHolding();
        alone.end();
    }

    /**
     * The statement stays queued for its database: each reader that holds the data shares the database past it
     * before the one before it ends, so the database is never free. Passed so a few times, the statement has the
     * turn, and is in once the last of those readers has ended.
     */
    @Test
    public void aStatementQueuedForItsDatabaseIsPassedByOnlyAFewReadersThatHoldTheData()
            throws InterruptedException {
        final EngineWaitingTurn turn = access.dataLock().turn();
        ScriptedHolder reader = readerHoldingData(0);
        reader.awaitHolding();
        final ScriptedHolder local = started(new ScriptedHolder("the statement local to d1") {
            @Override
            protected void come() {
                final EngineDatabaseHolds holds = access.lockLocal("d1");
                try {
                    held();
                } finally {
                    access.unlockLocal(holds);
                }
            }
        });
        BlockedThread.await(local.thread(), EngineDatabaseHolds.class, "takeAlone", null);
        int passed = 0;
        while (!turn.taken() && passed < ROUNDS) {
            // A reader arrives and shares the database past the statement; then the reader before it ends.
            final ScriptedHolder next = readerHoldingData(passed + 1);
            next.awaitHolding();
            reader.end();
            reader = next;
            passed++;
            assertFalse(local.holds(), "the database was never free");
        }
        if (!turn.taken()) {
            reader.end();
            local.awaitHolding();
            local.end();
            fail("the statement was passed " + passed + " times, for as long as readers kept arriving");
        }
        assertEquals(EngineWaitingTurn.PATIENCE, passed, "how often it was passed before it had the turn");
        final ScriptedHolder late = readerHoldingData(passed + 1);
        BlockedThread.await(late.thread(), EngineWaitingTurn.class, "standBehind", null);
        assertFalse(local.holds(), "a reader of its database is still running");
        reader.end();
        local.awaitHolding();
        assertFalse(turn.taken(), "the turn is given up once the statement holds what it waited for");
        assertFalse(late.holds(), "a reader that arrived after the statement had the turn went first");
        local.end();
        late.awaitHolding();
        late.end();
    }

    @Test
    public void whatAnEndingSessionLeftInADatabaseIsDroppedAfterAFewRounds() throws InterruptedException {
        isPassedOverOnlyAFewTimes(new ScriptedHolder("the statement local to d1") {
            @Override
            protected void come() {
                final EngineDatabaseHolds holds = access.lockLocal("d1");
                try {
                    held();
                } finally {
                    access.unlockLocal(holds);
                }
            }
        }, "takeAll", false);
    }

    @Test
    public void aStatementThatChangesADatabaseAloneIsInAfterAFewRounds() throws InterruptedException {
        isPassedOverOnlyAFewTimes(createIn(false), "takeAll", false);
    }

    @Test
    public void aStatementThatHoldsADatabaseSharingTheDataIsInAfterAFewRounds() throws InterruptedException {
        isPassedOverOnlyAFewTimes(createIn(true), "share", true);
    }
}
