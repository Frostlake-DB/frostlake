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
package dev.frostlake.persistence;

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
        assertEquals(0L, Files.size(directory.resolve(DataDirectoryLock.LOCK_FILE_NAME)), "the file names no holder");
        DataDirectoryLock.acquire(directory).release();
    }

    /**
     * Another process is refused while this one holds the directory, and still is after this process was refused it a
     * second time: a process that opened and closed the lock file again would have let its own lock go by that.
     */
    @Test
    public void anotherProcessIsRefusedForAsLongAsTheDirectoryIsHeld() throws Exception {
        final String refusal = "Data directory " + directory + " is open in another Frostlake process (process "
            + ProcessHandle.current().pid() + "). A directory takes one process at a time: end the other one, or name a"
            + " different directory.";
        final DataDirectoryLock held = DataDirectoryLock.acquire(directory);
        try {
            assertEquals(refusal, LockingProcess.run(directory));
            final IOException again = assertThrows(IOException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    DataDirectoryLock.acquire(directory);
                }
            });
            assertEquals("Data directory " + directory + " is already open in this process. Connections of one"
                + " jdbc:frostlake:file: URL share it; any other engine needs a directory of its own.",
                again.getMessage());
            assertEquals(refusal, LockingProcess.run(directory));
        } finally {
            held.release();
        }
        assertEquals("taken", LockingProcess.run(directory));
    }

    /**
     * A lock file that can be opened and locked and not written: the file of the platform's that answers every write
     * as a full disk does. The holder's name cannot be written into it, so the directory is not taken - and is not
     * left locked in this process either, where no other attempt could take it for as long as the process lives.
     */
    @Test
    public void aLockWhoseOwnerCannotBeWrittenIsLetGoAgain() throws IOException {
        final Path full = Paths.get("/dev/full");
        assumeTrue(Files.isWritable(full), "the platform has a file that refuses every write");
        final Path lockFile = directory.resolve(DataDirectoryLock.LOCK_FILE_NAME);
        try {
            Files.createSymbolicLink(lockFile, full);
        } catch (final UnsupportedOperationException | IOException noLinks) {
            assumeTrue(false, "the platform links a name to that file");
        }
        assertThrows(IOException.class, new Executable() {
            @Override
            public void execute() throws IOException {
                DataDirectoryLock.acquire(directory);
            }
        });
        // The file is locked by nothing of this process: a lock left behind would refuse this one as overlapping.
        try (RandomAccessFile opened = new RandomAccessFile(full.toFile(), "rw")) {
            final FileLock free = opened.getChannel().tryLock();
            assertNotNull(free, "the lock of the failed attempt was released");
            free.release();
        }
        // And the directory is taken as soon as its lock file can be written.
        Files.delete(lockFile);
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

    /** Engines that keep a log here and name no data directory share it within the process, and keep others out. */
    @Test
    public void aLogsDirectoryIsSharedInTheProcessAndNoFurther() throws Exception {
        final DataDirectoryLock one = DataDirectoryLock.share(directory);
        final DataDirectoryLock two = DataDirectoryLock.share(directory);
        assertThrows(IOException.class, new Executable() {
            @Override
            public void execute() throws IOException {
                DataDirectoryLock.acquire(directory);
            }
        });
        one.release();
        final String refusal = "Data directory " + directory + " is open in another Frostlake process (process "
            + ProcessHandle.current().pid() + "). A directory takes one process at a time: end the other one, or name a"
            + " different directory.";
        assertEquals(refusal, LockingProcess.run(directory), "one engine still holds it");
        two.release();
        assertEquals("taken", LockingProcess.run(directory));
    }

    @Test
    public void anEngineWithALogAndNoDataDirectoryKeepsASecondProcessOut() throws Exception {
        Files.createDirectories(directory.resolve("stages"));
        final EngineConfig config = new EngineConfig(new Properties());
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, directory.resolve("wal.log").toString());
        final DatabaseEngine engine = new DatabaseEngine(config);
        try {
            assertTrue(LockingProcess.run(directory).startsWith("Data directory " + directory
                + " is open in another Frostlake process (process "));
        } finally {
            engine.shutdown();
        }
        assertEquals("taken", LockingProcess.run(directory));
    }
}
