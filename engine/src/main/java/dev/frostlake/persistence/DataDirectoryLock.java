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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The guard that keeps two processes off one data directory (see {@link DataDirectory}).
 *
 * <p>It is an operating-system lock on {@code frostlake.lock}, not the mere existence of that file.
 * That distinction is the whole point: a lock the OS holds is released when the process ends
 * <em>however</em> it ends — cleanly, killed, or crashed — while a sentinel file outlives the process
 * that made it. With a sentinel, force-quitting a SQL client left the directory permanently
 * unopenable, and the only cure was knowing to delete a file nobody told you about.
 *
 * <p>The file therefore stays where it is once made, empty while nobody holds the directory. Removing it on release
 * would let a process that had opened it before lock a file no path names any more, while the next one locks a new one.
 * While the directory is held the file records the holder's process id, but only so a refusal can say who has it.
 *
 * <p>On Unix a process loses its lock on a file as soon as it closes <em>any</em> descriptor of that file, not only the
 * one it locked. So the holder never opens the file a second time, not to read it and not to try the lock again: which
 * directories this process holds is kept here, and asked before the file is touched.
 */
final class DataDirectoryLock {

    private static final Logger logger = LoggerFactory.getLogger(DataDirectoryLock.class);
    static final String LOCK_FILE_NAME = "frostlake.lock";
    /** The lock files this process holds or is about to. */
    private static final Set<Path> HELD = new HashSet<>();
    /** Of those, the ones engines without a data directory of their own hold together (see {@link #share}). */
    private static final Map<Path, DataDirectoryLock> SHARED = new HashMap<>();

    private final Path lockFile;
    private final RandomAccessFile handle;
    private final FileLock lock;
    private boolean released;
    /** How many engines hold it together; guarded by {@link #HELD}. */
    private int sharers;

    private DataDirectoryLock(final Path lockFile, final RandomAccessFile handle, final FileLock lock) {
        this.lockFile = lockFile;
        this.handle = handle;
        this.lock = lock;
    }

    /**
     * Take the directory, or fail with a message naming whoever holds it.
     *
     * @param directory the directory, which is there
     * @throws IOException if another live process holds the directory, or the lock cannot be taken
     */
    static DataDirectoryLock acquire(final Path directory) throws IOException {
        // One spelling for one directory, or this process would open the file it has locked by another.
        final Path lockFile = directory.toRealPath().resolve(LOCK_FILE_NAME);
        synchronized (HELD) {
            if (!HELD.add(lockFile)) {
                throw new DirectoryInUseException("Data directory " + directory
                    + " is already open in this process. Connections of one jdbc:frostlake:file: URL share it; any"
                    + " other engine needs a directory of its own.");
            }
        }
        boolean taken = false;
        try {
            final DataDirectoryLock lock = lock(directory, lockFile);
            taken = true;
            return lock;
        } finally {
            if (!taken) {
                forget(lockFile);
            }
        }
    }

    /**
     * Takes the directory for an engine that keeps a write-ahead log in it and names no data directory: another
     * process is kept out, while engines of this one that share it so may be several, as they could before. Each
     * releases what it took.
     *
     * @param directory the directory, which is there
     * @return the lock, the same for every engine of the process that shares it
     * @throws IOException if another live process holds the directory, an engine of this one has it for its own, or
     *     the lock cannot be taken
     */
    static DataDirectoryLock share(final Path directory) throws IOException {
        final Path lockFile = directory.toRealPath().resolve(LOCK_FILE_NAME);
        synchronized (HELD) {
            DataDirectoryLock shared = SHARED.get(lockFile);
            if (shared == null) {
                shared = acquire(directory);
                SHARED.put(lockFile, shared);
            }
            shared.sharers++;
            return shared;
        }
    }

    /** {@link #acquire}'s work, for the one caller of this process that asks for the file now. */
    private static DataDirectoryLock lock(final Path directory, final Path lockFile) throws IOException {
        final RandomAccessFile handle = new RandomAccessFile(lockFile.toFile(), "rw");
        boolean taken = false;
        try {
            final FileChannel channel = handle.getChannel();
            final FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (final IOException noLocks) {
                throw new IOException("Data directory " + directory + " cannot be locked, which keeps a second process"
                    + " out of it: " + noLocks.getMessage(), noLocks);
            }
            if (lock == null) {
                throw new DirectoryInUseException("Data directory " + directory
                    + " is open in another Frostlake process" + describeHolder(lockFile)
                    + ". A directory takes one process at a time: end the other one, or name a different"
                    + " directory.");
            }
            writeOwner(handle);
            taken = true;
            return new DataDirectoryLock(lockFile, handle, lock);
        } finally {
            if (!taken) {
                close(handle);
            }
        }
    }

    /** Release the directory, once every engine that shares it has; a further call does nothing. */
    void release() {
        synchronized (HELD) {
            if (SHARED.get(lockFile) == this) {
                sharers--;
                if (sharers > 0) {
                    return;
                }
                SHARED.remove(lockFile);
            }
        }
        letGo();
    }

    private synchronized void letGo() {
        if (released) {
            return;
        }
        released = true;
        try {
            // Emptied while it is still held, so that a leftover names no holder.
            handle.setLength(0);
        } catch (final IOException e) {
            logger.debug("Could not empty {}", lockFile, e);
        }
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } catch (final IOException e) {
            logger.debug("Could not release the lock on {}", lockFile, e);
        }
        close(handle);
        forget(lockFile);
    }

    private static void forget(final Path lockFile) {
        synchronized (HELD) {
            HELD.remove(lockFile);
        }
    }

    /** " (process 12345)" when the holder wrote its id, empty when it is unreadable. */
    private static String describeHolder(final Path lockFile) {
        try {
            for (final String line : Files.readAllLines(lockFile, StandardCharsets.UTF_8)) {
                if (line.startsWith("pid=")) {
                    return " (process " + line.substring("pid=".length()).trim() + ")";
                }
            }
        } catch (final IOException unreadable) {
            // The holder may not have written yet; the message is just less specific.
            return "";
        }
        return "";
    }

    /** Writes who holds the directory into the locked file, for a refusal's message. */
    private static void writeOwner(final RandomAccessFile handle) throws IOException {
        handle.setLength(0);
        handle.write(("pid=" + ProcessHandle.current().pid() + System.lineSeparator())
            .getBytes(StandardCharsets.UTF_8));
        handle.getFD().sync();
    }

    /** Closes the file and with it the channel its lock was taken through. */
    private static void close(final RandomAccessFile handle) {
        try {
            handle.close();
        } catch (final IOException ignored) {
            // Nothing left to do about it.
            logger.debug("Could not close a data directory's lock file", ignored);
        }
    }
}
