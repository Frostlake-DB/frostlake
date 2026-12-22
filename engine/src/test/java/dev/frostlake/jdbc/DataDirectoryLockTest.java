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
package dev.frostlake.jdbc;

import dev.frostlake.BoundedWait;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A data directory has one holder at a time, also while one lets it go and others ask for it. */
public class DataDirectoryLockTest {

    private static final int THREADS = 8;
    private static final long CONTENDED_MILLIS = 1500;

    @TempDir
    Path directory;

    @Test
    public void aHeldDirectoryIsRefusedAndAReleasedOneTaken() throws IOException {
        final DataDirectoryLock held = DataDirectoryLock.acquire(directory);
        assertThrows(IOException.class, new Executable() {
            @Override
            public void execute() throws IOException {
                DataDirectoryLock.acquire(directory);
            }
        });
        held.release();
        assertFalse(Files.exists(directory.resolve(DataDirectoryLock.LOCK_FILE_NAME)));
        DataDirectoryLock.acquire(directory).release();
    }

    @Test
    public void theDirectoryNeverHasTwoHolders() throws InterruptedException {
        final AtomicInteger holders = new AtomicInteger();
        final AtomicInteger together = new AtomicInteger();
        final AtomicInteger taken = new AtomicInteger();
        final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONTENDED_MILLIS);
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < THREADS; i++) {
            final Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (System.nanoTime() < until) {
                        final DataDirectoryLock lock;
                        try {
                            lock = DataDirectoryLock.acquire(directory);
                        } catch (final IOException held) {
                            continue;
                        }
                        if (holders.incrementAndGet() > 1) {
                            together.incrementAndGet();
                        }
                        taken.incrementAndGet();
                        Thread.yield();
                        holders.decrementAndGet();
                        lock.release();
                    }
                }
            });
            thread.start();
            threads.add(thread);
        }
        for (final Thread thread : threads) {
            BoundedWait.join(thread);
        }
        assertTrue(taken.get() > 1, "the directory changed hands");
        assertEquals(0, together.get(), "times it had two holders");
    }
}
