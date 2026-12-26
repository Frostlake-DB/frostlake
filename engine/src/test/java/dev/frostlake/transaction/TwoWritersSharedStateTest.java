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
package dev.frostlake.transaction;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.storage.Row;
import dev.frostlake.stream.StreamManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a statement of one session writes into state the whole engine shares, while a statement of another session
 * writes into the same state for other tables: a transaction's buffered changes and logs, which a statement that
 * moves or reshapes a table follows in every open transaction, and the versions a statement whose DML applies at
 * once gathers for the streams it changes. Each holds what both wrote.
 */
public class TwoWritersSharedStateTest {

    private static final long PATIENCE_SECONDS = 60;

    private static final int ROUNDS = 2000;

    /** How many times the other statement moves the table while the transaction writes. */
    private static final int MOVES = 300;

    /** How many times each race is run. */
    private static final int REPEATS = 30;

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE a (k INT)");
        engine.execute("CREATE TABLE b (k INT)");
        engine.execute("CREATE STREAM sa ON TABLE a");
        engine.execute("CREATE STREAM sb ON TABLE b");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private Stream stream(final String name) {
        return engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getStream(name);
    }

    @Test
    public void aStatementWritesTheVersionsOfItsOwnChangesAndNoOtherStatements() throws InterruptedException {
        final StreamManager streams = engine.getStreamManager();
        final int beforeA = stream("SA").getPendingVersions().size();
        final int beforeB = stream("SB").getPendingVersions().size();
        final CountDownLatch changed = new CountDownLatch(1);
        final CountDownLatch ended = new CountDownLatch(1);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread other = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    streams.trackInsert("D.PUBLIC.A", new Row(1), 1L);
                    changed.countDown();
                    ended.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
                    streams.endImmediateStatement(engine.getStorageEngine(), null);
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        other.start();
        assertTrue(changed.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
        streams.trackInsert("D.PUBLIC.B", new Row(2), 2L);
        streams.endImmediateStatement(engine.getStorageEngine(), null);
        assertEquals(beforeB + 1, stream("SB").getPendingVersions().size(), "this statement's version");
        assertEquals(beforeA, stream("SA").getPendingVersions().size(), "not the other statement's, still running");
        ended.countDown();
        other.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(beforeA + 1, stream("SA").getPendingVersions().size(), "which writes its own as it ends");
    }

    @Test
    public void aTransactionKeepsWhatItWritesWhileAnotherStatementMovesAndReshapesATableItHolds()
            throws InterruptedException {
        for (int round = 0; round < REPEATS; round++) {
            writeSetRound();
        }
    }

    private static void writeSetRound() throws InterruptedException {
        final TransactionWriteSet written = new TransactionWriteSet();
        written.recordInsert("D1.S.X", new Row(1, 2));
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread mover = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
                    String at = "D1.S.X";
                    for (int i = 0; i < MOVES; i++) {
                        final String to = "D1.S.X#" + i;
                        written.retarget(Collections.singletonMap(at, to));
                        at = to;
                        written.appendColumnSlot(at, 3, null);
                        written.dropColumnSlot(at, 2);
                    }
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        mover.start();
        start.countDown();
        for (int i = 0; i < ROUNDS && failed.get() == null; i++) {
            written.recordInsert("D2.S.T" + i, new Row(i));
        }
        mover.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        int others = 0;
        int moved = 0;
        for (final String table : written.changedTables()) {
            if (table.startsWith("D2.")) {
                others++;
                assertEquals(1, written.pendingInserts(table).size(), table);
            } else {
                moved++;
                assertEquals("[1, 2]", String.valueOf(written.pendingInserts(table).get(0).getValues()), table);
            }
        }
        assertEquals(ROUNDS, others, "every row written meanwhile is held");
        assertEquals(1, moved, "the moved table is held once, under its last name");
    }

    @Test
    public void aTransactionsLogsAndLocksFollowAMovedTableWhileItWritesAnother() throws InterruptedException {
        for (int round = 0; round < REPEATS; round++) {
            logsRound();
        }
    }

    private void logsRound() throws InterruptedException {
        final Transaction transaction = new Transaction(1L, engine.getCatalog(), engine.getStorageEngine(),
            engine.getStreamManager());
        transaction.logInsert("D1.S.X", 1, 1L, new Row(1));
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicReference<String> last = new AtomicReference<String>();
        final Thread mover = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    start.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
                    String at = "D1.S.X";
                    for (int i = 0; i < MOVES; i++) {
                        final String to = "D1.S.X#" + i;
                        synchronized (transaction) {
                            transaction.getWriteSet().retarget(Collections.singletonMap(at, to));
                            transaction.retargetTableLocks(Collections.singletonMap(at, to));
                            transaction.retargetLogs(Collections.singletonMap(at, to));
                        }
                        at = to;
                        if (!transaction.hasWritten(at)) {
                            throw new AssertionError("the moved table is written under " + at);
                        }
                        transaction.getAllTableLocks();
                    }
                    last.set(at);
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        mover.start();
        start.countDown();
        for (int i = 0; i < ROUNDS && failed.get() == null; i++) {
            transaction.logInsert("D2.S.T" + i, 1, 1L, new Row(i));
        }
        mover.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(ROUNDS + 1, transaction.getLogCount(), "every operation logged meanwhile is held");
        assertTrue(transaction.hasWritten(last.get()));
        assertTrue(transaction.hasWritten("D2.S.T" + (ROUNDS - 1)));
    }
}
