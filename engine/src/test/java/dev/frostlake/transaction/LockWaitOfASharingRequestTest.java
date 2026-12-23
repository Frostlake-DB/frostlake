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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request that only shares the engine where it meets another session's lock gives nothing up by waiting: it would
 * keep the holder's COMMIT out until its timeout. The wait refuses it at once, as a request that may not wait is
 * refused, giving nothing up and never pausing. The statements that reach a wait so are run again holding the
 * engine alone first (see {@code BlockReadsOfAHeldStreamWaitTest}); this is what is left for one that is not.
 */
public class LockWaitOfASharingRequestTest {

    @Test
    public void aRequestThatOnlySharesTheEngineIsRefusedAtOnce() throws InterruptedException {
        final DatabaseEngine engine = new DatabaseEngine();
        final TransactionManager transactions = engine.getTransactionManager();
        final CountDownLatch began = new CountDownLatch(1);
        final CountDownLatch refused = new CountDownLatch(1);
        final Transaction[] holder = new Transaction[1];
        final Thread holding = new Thread(new Runnable() {
            @Override
            public void run() {
                holder[0] = transactions.beginTransaction();
                began.countDown();
                try {
                    refused.await(EngineSessions.LONG_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                transactions.rollback();
            }
        }, "lock-holder");
        holding.start();
        final int[] calls = new int[1];
        try {
            assertTrue(began.await(EngineSessions.LONG_WAIT_MILLIS, TimeUnit.MILLISECONDS), "the holder began");
            TableLockGate.register(new EngineLockRelease() {
                @Override
                public void release() {
                    calls[0]++;
                }

                @Override
                public void pause(final long millis) {
                    calls[0]++;
                }

                @Override
                public void reacquire() {
                    calls[0]++;
                }

                @Override
                public boolean sharesOnly() {
                    return true;
                }
            });
            final TableLockWait held = new TableLockWait(holder[0], "D.PUBLIC.T", "T");
            final RuntimeException refusal = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    held.await(transactions, 43200L, System.nanoTime(), 300L, new LockWaitStop() {
                        @Override
                        public void check() {
                        }

                        @Override
                        public String waitingQueryId() {
                            return "waiting-statement";
                        }

                        @Override
                        public RuntimeException interrupted() {
                            return new IllegalStateException("interrupted");
                        }
                    });
                }
            });
            assertEquals("Statement '<QID>' has locked table 'T' in transaction " + holder[0].getPublicId()
                + " and this lock has not yet been released.\nYour statement 'waiting-statement' was aborted because "
                + "waiting for this lock is currently not allowed.", refusal.getMessage().replaceAll(
                    "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<QID>"));
            assertEquals(0, calls[0], "nothing was given up, and nothing waited for");
        } finally {
            TableLockGate.unregister();
            refused.countDown();
            EngineSessions.join(holding, "the holder ended");
            engine.shutdown();
        }
    }
}
