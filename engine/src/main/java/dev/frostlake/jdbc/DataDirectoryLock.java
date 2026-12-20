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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.UUID;

/**
 * The guard that keeps two processes off one {@code jdbc:frostlake:file:} data directory.
 *
 * <p>It is an operating-system lock on {@code frostlake.lock}, not the mere existence of that file.
 * That distinction is the whole point: a lock the OS holds is released when the process ends
 * <em>however</em> it ends — cleanly, killed, or crashed — while a sentinel file outlives the process
 * that made it. With a sentinel, force-quitting a SQL client left the directory permanently
 * unopenable, and the only cure was knowing to delete a file nobody told you about.
 *
 * <p>A leftover file from an older run is therefore harmless now: the lock is taken on it and the run
 * continues. The file still records the holder's process id, but only so a refusal can say who has it.
 */
final class DataDirectoryLock {

    private static final Logger logger = LoggerFactory.getLogger(DataDirectoryLock.class);
    static final String LOCK_FILE_NAME = "frostlake.lock";

    private final Path lockFile;
    private final RandomAccessFile handle;
    private final FileChannel channel;
    private final FileLock lock;

    private DataDirectoryLock(final Path lockFile, final RandomAccessFile handle,
                              final FileChannel channel, final FileLock lock) {
        this.lockFile = lockFile;
        this.handle = handle;
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Take the directory, or fail with a message naming whoever holds it.
     *
     * @throws IOException if another live process holds the directory, or the lock cannot be taken
     */
    static DataDirectoryLock acquire(final Path directory) throws IOException {
        while (true) {
            final DataDirectoryLock taken = tryAcquire(directory);
            if (taken != null) {
                return taken;
            }
        }
    }

    /** {@link #acquire} once: null where the file locked was one the holder before had just removed. */
    private static DataDirectoryLock tryAcquire(final Path directory) throws IOException {
        final Path lockFile = directory.resolve(LOCK_FILE_NAME);
        final RandomAccessFile handle = new RandomAccessFile(lockFile.toFile(), "rw");
        final FileChannel channel = handle.getChannel();
        final FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (final OverlappingFileLockException alreadyOurs) {
            // This JVM already holds it. Connections sharing a directory share one engine, so reaching
            // here means two engines were opened for one directory — a bug worth failing loudly on.
            close(handle, channel);
            throw new IOException("Data directory " + directory
                + " is already open in this process. Reuse the existing connection instead.");
        } catch (final IOException cannotLock) {
            close(handle, channel);
            throw cannotLock;
        }
        if (lock == null) {
            final String holder = describeHolder(lockFile);
            close(handle, channel);
            throw new IOException("Data directory " + directory
                + " is open in another Frostlake process" + holder
                + ". A directory takes one process at a time — close the other one, or point this"
                + " connection at a different directory.");
        }
        boolean owned = false;
        try {
            owned = owns(lockFile, writeOwner(handle));
        } finally {
            if (!owned) {
                close(handle, channel);
            }
        }
        return owned ? new DataDirectoryLock(lockFile, handle, channel, lock) : null;
    }

    /**
     * Whether the path still names the file just locked. The holder before removes the file as it goes, so a file
     * opened before that and locked after it is no longer the one the next process opens.
     *
     * @param lockFile the path
     * @param written  what was written into the locked file, which no other holds
     */
    private static boolean owns(final Path lockFile, final String written) {
        try {
            return written.equals(Files.readString(lockFile, StandardCharsets.UTF_8));
        } catch (final NoSuchFileException removed) {
            return false;
        } catch (final IOException unreadable) {
            // Where a lock keeps others from reading the file, it also keeps the open file from being removed.
            return true;
        }
    }

    /** Release the directory and tidy the lock file away. */
    void release() {
        // Removed while it is still held: removed after, it could be the file another process has locked meanwhile,
        // and a third would lock a new one beside it.
        boolean removed = false;
        try {
            removed = Files.deleteIfExists(lockFile);
        } catch (final IOException e) {
            logger.debug("Could not remove {} while it is held", lockFile, e);
        }
        try {
            if (lock.isValid()) {
                lock.release();
            }
        } catch (final IOException e) {
            logger.debug("Could not release the lock on {}", lockFile, e);
        }
        close(handle, channel);
        if (!removed) {
            // Harmless: the lock is gone, and a leftover file blocks nothing.
            logger.debug("Left {} behind", lockFile);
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
        }
        return "";
    }

    /**
     * Writes who holds the directory into the locked file.
     *
     * @return what was written: the process, for a message, and a text no other hold writes
     */
    private static String writeOwner(final RandomAccessFile handle) throws IOException {
        final String owner = "pid=" + ProcessHandle.current().pid() + System.lineSeparator()
            + "hold=" + UUID.randomUUID() + System.lineSeparator();
        handle.setLength(0);
        handle.write(owner.getBytes(StandardCharsets.UTF_8));
        handle.getFD().sync();
        return owner;
    }

    private static void close(final RandomAccessFile handle, final FileChannel channel) {
        try {
            channel.close();
        } catch (final IOException ignored) {
            // Closing the handle below releases the descriptor either way.
        }
        try {
            handle.close();
        } catch (final IOException ignored) {
            // Nothing left to do about it.
        }
    }
}
