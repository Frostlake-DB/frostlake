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


package dev.frostlake.replication;

import dev.frostlake.EngineQueueWait;
import dev.frostlake.http.SessionContext;
import dev.frostlake.persistence.DatabaseCopy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A copy of a database is of one moment, and a refresh puts it in place as one step, whatever other sessions do
 * meanwhile: each case fixes where the other session's statement falls, in both lock modes.
 */
public class ReplicaRefreshInterleavingTest {

    private static volatile CountDownLatch paused;
    private static volatile CountDownLatch resumed;

    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;

    /**
     * What the reader's statement calls part-way: it tells the test it is there, and waits to be let on.
     *
     * @param value any number
     * @return the number
     */
    public static int pause(final int value) {
        paused.countDown();
        try {
            if (!resumed.await(2, TimeUnit.MINUTES)) {
                throw new IllegalStateException("the paused statement was never let on");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return value;
    }

    private void start(final boolean parallelWrites) {
        primary = ReplicaTestAccount.open("PRIM", parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites);
        primary.run("CREATE DATABASE src", "USE SCHEMA src.public",
            "CREATE TABLE a (bal INT)", "CREATE TABLE b (bal INT)",
            "INSERT INTO a VALUES (1000)", "INSERT INTO b VALUES (0)");
        secondary.replicate("rep", primary, "src");
        secondary.run("CREATE DATABASE own", "USE SCHEMA own.public");
        secondary.refresh("REP", primary, "SRC");
    }

    @AfterEach
    public void stop() {
        if (primary != null) {
            primary.close();
        }
        if (secondary != null) {
            secondary.close();
        }
    }

    private String balances(final ReplicaTestAccount account, final String database) {
        return account.say("SELECT a.bal || '/' || b.bal FROM " + database + ".public.a a, " + database
            + ".public.b b");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCopyIsOfTheMomentOfItsLookWhateverIsWrittenWhileItIsMade(final boolean parallelWrites) {
        start(parallelWrites);
        final SessionContext writer = primary.newSession();
        primary.engine().listenToReplicaRefreshes(new QuietReplicaRefreshListener() {
            @Override
            public void copyLooked(final String database) {
                // The engine is let go and the copy not made yet: a transfer commits, and a table is created.
                assertEquals("", unrefused(primary.say(writer, "BEGIN")));
                primary.say(writer, "UPDATE src.public.a SET bal = bal - 100");
                primary.say(writer, "UPDATE src.public.b SET bal = bal + 100");
                primary.say(writer, "COMMIT");
                primary.say(writer, "CREATE TABLE src.public.late (x INT)");
            }
        });
        final DatabaseCopy copy = primary.engine().copyOfDatabase("SRC");
        primary.engine().listenToReplicaRefreshes(null);
        assertEquals("900/100", balances(primary, "src"));
        secondary.engine().applyReplica("REP", copy);
        assertEquals("1000/0", balances(secondary, "rep"));
        assertEquals("A ;; B", secondary.say("SELECT table_name FROM rep.information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' ORDER BY 1"));
        // The next copy holds the transfer whole.
        secondary.refresh("REP", primary, "SRC");
        assertEquals("900/100", balances(secondary, "rep"));
    }

    private static String unrefused(final String answered) {
        return answered.startsWith("REFUSED") ? answered : "";
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void whatATransactionHasNotCommittedIsInNoCopy(final boolean parallelWrites) {
        start(parallelWrites);
        final SessionContext writer = primary.newSession();
        primary.say(writer, "BEGIN");
        primary.say(writer, "UPDATE src.public.a SET bal = bal - 100");
        primary.say(writer, "UPDATE src.public.b SET bal = bal + 100");
        secondary.refresh("REP", primary, "SRC");
        assertEquals("1000/0", balances(secondary, "rep"));
        primary.say(writer, "COMMIT");
        secondary.refresh("REP", primary, "SRC");
        assertEquals("900/100", balances(secondary, "rep"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementSentWhileTheContentIsBuiltReadsWhatTheDatabaseHeldBefore(final boolean parallelWrites) {
        start(parallelWrites);
        primary.run("UPDATE a SET bal = 900", "UPDATE b SET bal = 100", "CREATE TABLE c (x INT)");
        final AtomicReference<String> seen = new AtomicReference<String>();
        final SessionContext reader = secondary.newSession();
        secondary.engine().listenToReplicaRefreshes(new QuietReplicaRefreshListener() {
            @Override
            public void built(final String database) {
                seen.set(balances(secondary, "rep") + " " + secondary.say(reader,
                    "SELECT COUNT(*) FROM rep.information_schema.tables WHERE table_schema = 'PUBLIC'"));
            }
        });
        assertTrue(secondary.refresh("REP", primary, "SRC").wasBuiltBeside());
        assertEquals("1000/0 2", seen.get());
        assertEquals("900/100", balances(secondary, "rep"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aReaderThatRunsAcrossTheRefreshFinishesOnTheContentItStartedWith(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        secondary.run("CREATE FUNCTION own.public.pause(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'Q.f' AS $$ "
            + "class Q { public static int f(int x) { return "
            + "dev.frostlake.replication.ReplicaRefreshInterleavingTest.pause(x); } } $$");
        primary.run("UPDATE a SET bal = 900", "UPDATE b SET bal = 100");
        paused = new CountDownLatch(1);
        resumed = new CountDownLatch(1);
        final SessionContext reader = secondary.newSession();
        final AtomicReference<String> read = new AtomicReference<String>();
        final Thread reading = new Thread(new Runnable() {
            @Override
            public void run() {
                read.set(secondary.say(reader, "SELECT a.bal || '/' || b.bal FROM rep.public.a a,"
                    + " (SELECT own.public.pause(1) x) p, rep.public.b b"));
            }
        }, "replica-reader");
        reading.start();
        assertTrue(paused.await(2, TimeUnit.MINUTES), "the reader never came to its pause");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread refreshing = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    secondary.refresh("REP", primary, "SRC");
                } catch (final Throwable failed) {
                    failure.set(failed);
                }
            }
        }, "replica-refresher");
        refreshing.start();
        // The refresh has built its content and waits to hold the engine alone: the reader holds it still.
        EngineQueueWait.untilQueued(secondary.engine(), refreshing);
        resumed.countDown();
        reading.join(TimeUnit.MINUTES.toMillis(2));
        assertFalse(reading.isAlive(), "the reader did not end");
        refreshing.join(TimeUnit.MINUTES.toMillis(2));
        assertFalse(refreshing.isAlive(), "the refresh did not end");
        assertEquals(null, failure.get());
        assertEquals("1000/0", read.get());
        assertEquals("900/100", balances(secondary, "rep"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCopyIsTakenBesideAQueryThatRunsOnThePrimary(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        primary.run("CREATE DATABASE own", "CREATE FUNCTION own.public.pause(x INT) RETURNS INT LANGUAGE JAVA"
            + " HANDLER = 'Q.f' AS $$ class Q { public static int f(int x) { return "
            + "dev.frostlake.replication.ReplicaRefreshInterleavingTest.pause(x); } } $$",
            "UPDATE src.public.a SET bal = 900", "UPDATE src.public.b SET bal = 100");
        paused = new CountDownLatch(1);
        resumed = new CountDownLatch(1);
        final SessionContext reader = primary.newSession();
        final AtomicReference<String> read = new AtomicReference<String>();
        final Thread reading = new Thread(new Runnable() {
            @Override
            public void run() {
                read.set(primary.say(reader, "SELECT a.bal + own.public.pause(1) FROM src.public.a a"));
            }
        }, "primary-reader");
        reading.start();
        assertTrue(paused.await(2, TimeUnit.MINUTES), "the reader never came to its pause");
        // The query still runs: the refresh takes its copy beside it and does not wait for it to end.
        secondary.refresh("REP", primary, "SRC");
        assertEquals("900/100", balances(secondary, "rep"));
        assertTrue(reading.isAlive(), "the query ended before it was let on");
        resumed.countDown();
        reading.join(TimeUnit.MINUTES.toMillis(2));
        assertFalse(reading.isAlive(), "the reader did not end");
        assertEquals("901", read.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCopyOfAnEarlierMomentDoesNotReplaceTheContentOfALaterOne(final boolean parallelWrites) {
        start(parallelWrites);
        primary.run("UPDATE a SET bal = 950", "UPDATE b SET bal = 50");
        final DatabaseCopy earlier = primary.engine().copyOfDatabase("SRC");
        primary.run("UPDATE a SET bal = 900", "UPDATE b SET bal = 100");
        final DatabaseCopy later = primary.engine().copyOfDatabase("SRC");
        secondary.engine().applyReplica("REP", later);
        secondary.engine().applyReplica("REP", earlier);
        assertEquals("900/100", balances(secondary, "rep"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshThatFailsBeforeItPutsItsContentInPlaceChangesNothing(final boolean parallelWrites) {
        start(parallelWrites);
        primary.run("UPDATE a SET bal = 900", "UPDATE b SET bal = 100", "DROP TABLE b", "CREATE TABLE c (x INT)");
        secondary.engine().listenToReplicaRefreshes(new QuietReplicaRefreshListener() {
            @Override
            public void built(final String database) {
                throw new IllegalStateException("the refresh is cut off");
            }
        });
        final IllegalStateException cut = assertThrows(IllegalStateException.class,
            new Executable() {
                @Override
                public void execute() {
                    secondary.refresh("REP", primary, "SRC");
                }
            });
        assertEquals("the refresh is cut off", cut.getMessage());
        assertEquals("1000/0", balances(secondary, "rep"));
        assertEquals("A ;; B", secondary.say("SELECT table_name FROM rep.information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' ORDER BY 1"));
        secondary.engine().listenToReplicaRefreshes(null);
        secondary.refresh("REP", primary, "SRC");
        assertEquals("900", secondary.say("SELECT bal FROM rep.public.a"));
        assertEquals("A ;; C", secondary.say("SELECT table_name FROM rep.information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' ORDER BY 1"));
    }
}
