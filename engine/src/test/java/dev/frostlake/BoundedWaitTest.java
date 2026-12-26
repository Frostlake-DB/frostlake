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

import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.opentest4j.AssertionFailedError;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A wait for something that never comes fails, naming what it waited for. */
public class BoundedWaitTest {

    @Test
    public void aThreadThatStandsFailsTheWaitAndIsInterrupted() throws InterruptedException {
        final CountDownLatch never = new CountDownLatch(1);
        final Thread stuck = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    never.await();
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "stuck-worker");
        stuck.setDaemon(true);
        stuck.start();
        final AssertionFailedError failure = assertThrows(AssertionFailedError.class, new Executable() {
            @Override
            public void execute() throws InterruptedException {
                BoundedWait.join(stuck, 50);
            }
        });
        assertTrue(failure.getMessage().startsWith(
            "The thread \"stuck-worker\" has not ended within 50 ms. It stands"), failure.getMessage());
        BoundedWait.join(stuck);
        assertFalse(stuck.isAlive());
    }

    @Test
    public void aLatchThatStaysClosedFailsTheWait() {
        final AssertionFailedError failure = assertThrows(AssertionFailedError.class, new Executable() {
            @Override
            public void execute() throws InterruptedException {
                BoundedWait.await(new CountDownLatch(2), 50);
            }
        });
        assertEquals("The latch still waits for 2 call(s) after 50 ms", failure.getMessage());
    }
}
