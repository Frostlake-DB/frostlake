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

import dev.frostlake.BlockedThread;
import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Another session's statement that would write a table asks every open transaction whether it has written that
 * table (see {@link TableLockGate#requireFree}), and where it only shares the engine the transaction's own
 * statement may be noting changes at that moment. The answer is read while what it is read from stands still: the
 * asking thread waits for the transaction's own thread where that one is logging a change, and where it is
 * buffering one, and never walks a list that grows under it.
 */
public class TransactionWrittenTablesReadBesideWritesTest {

    private DatabaseEngine engine;
    private Transaction transaction;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("BEGIN TRANSACTION");
        transaction = engine.getTransactionManager().getActiveTransactions().iterator().next();
        transaction.getWriteSet().recordInsert("D.PUBLIC.BUFFERED", new Row(Integer.valueOf(1)), false);
        transaction.logInsert("D.PUBLIC.LOGGED", 0, 1L, new Row(Integer.valueOf(1)));
    }

    @AfterEach
    public void tearDown() {
        engine.execute("ROLLBACK");
        engine.shutdown();
    }

    /** Asks for three tables on a thread of its own, and tells what it was answered. */
    private Thread asking(final String[] answered) {
        final Thread asking = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answered[0] = transaction.hasWritten("d.public.buffered") + " "
                        + transaction.hasWritten("D.PUBLIC.LOGGED") + " " + transaction.hasWritten("D.PUBLIC.NEVER");
                } catch (final RuntimeException | Error failed) {
                    answered[0] = failed.toString();
                }
            }
        }, "another session's statement");
        asking.setDaemon(true);
        asking.start();
        return asking;
    }

    @Test
    public void aStatementThatAsksWaitsWhileTheTransactionLogsAChange() throws InterruptedException {
        final String[] answered = new String[1];
        final Thread asking;
        // What the transaction's own thread holds while it logs a change.
        synchronized (transaction) {
            asking = asking(answered);
            BlockedThread.await(asking, Transaction.class, "hasWritten", null);
            assertNull(answered[0], "it was answered from a log that was being written");
        }
        BoundedWait.join(asking);
        assertEquals("true true false", answered[0]);
    }

    @Test
    public void aStatementThatAsksWaitsWhileTheTransactionBuffersAChange() throws InterruptedException {
        final String[] answered = new String[1];
        final Thread asking;
        // What the transaction's own thread holds while it buffers a change.
        synchronized (transaction.getWriteSet()) {
            asking = asking(answered);
            BlockedThread.await(asking, TransactionWriteSet.class, "changedTables", null);
            assertNull(answered[0], "it was answered from changes that were being buffered");
        }
        BoundedWait.join(asking);
        assertEquals("true true false", answered[0]);
    }
}
