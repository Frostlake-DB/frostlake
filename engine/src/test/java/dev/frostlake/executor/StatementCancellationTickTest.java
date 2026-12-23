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
package dev.frostlake.executor;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * How often a statement's row loop looks whether the statement was canceled: once in every 1024 rows of its own
 * thread, whatever the row loops of statements on other threads have counted meanwhile.
 */
public class StatementCancellationTickTest {

    private static final int INTERVAL = 1024;

    /** The tick at which a canceled statement pinned on a new thread ends, or -1 where it does not in two intervals. */
    private static int endsAtTick() throws InterruptedException {
        final int[] endedAt = {-1};
        final AtomicReference<Throwable> unexpected = new AtomicReference<Throwable>();
        final Thread statement = new Thread(new Runnable() {
            @Override
            public void run() {
                final StatementCancellation token = new StatementCancellation(0);
                StatementCancellation.offer(token);
                final StatementCancellation displaced = StatementCancellation.begin(0, null);
                try {
                    token.cancel();
                    for (int tick = 1; tick <= 2 * INTERVAL; tick++) {
                        try {
                            StatementCancellation.tick();
                        } catch (final StatementCanceledException canceled) {
                            endedAt[0] = tick;
                            return;
                        }
                    }
                } catch (final RuntimeException failed) {
                    unexpected.set(failed);
                } finally {
                    StatementCancellation.end(displaced);
                }
            }
        });
        statement.start();
        statement.join(30_000);
        assertFalse(statement.isAlive(), "the statement's thread never ended");
        assertNull(unexpected.get());
        return endedAt[0];
    }

    /** Counts rows on a thread of its own, as another statement's loop does. */
    private static void tickElsewhere(final int ticks) throws InterruptedException {
        final Thread other = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int tick = 0; tick < ticks; tick++) {
                    StatementCancellation.tick();
                }
            }
        });
        other.start();
        other.join(30_000);
        assertFalse(other.isAlive(), "the other thread never ended");
    }

    @Test
    public void aCanceledStatementEndsAtTheLastRowOfItsOwnInterval() throws InterruptedException {
        assertEquals(INTERVAL, endsAtTick());
    }

    @Test
    public void theRowsOtherThreadsCountDoNotMoveAStatementsCheck() throws InterruptedException {
        tickElsewhere(500);
        assertEquals(INTERVAL, endsAtTick());
        tickElsewhere(INTERVAL + 7);
        assertEquals(INTERVAL, endsAtTick());
    }
}
