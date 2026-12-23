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

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forcing files and directories' entries onto the disk. A file created, or renamed into place, is durable only once the
 * directory naming it is: a crash before that may lose the name although the file's bytes were forced.
 *
 * <p>A thread whose interrupt flag is set forces them as any other does (see {@link InterruptHold}): a file through
 * its descriptor, which an interrupt cannot close, and a directory, which only a channel opens, with the flag taken
 * down and again when an interrupt arriving meanwhile closed the channel under it.
 *
 * <p>Not every platform forces a directory. One that opens none for it (Windows) makes a rename durable by itself,
 * and some filesystems open a directory and refuse to force it; the engine runs on both, so such a refusal is passed
 * over. A filesystem that has forced a directory for this process does force them, though: a force it then fails is
 * the disk's failure, and is raised as a failed write of a file is.
 */
final class DurableFiles {

    private static final Logger logger = LoggerFactory.getLogger(DurableFiles.class);

    /** The filesystems that have forced a directory's entries for this process (see {@link #filesystemOf}). */
    private static final Set<Object> FORCING = ConcurrentHashMap.newKeySet();

    /** The filesystems whose refusal to force a directory was told, which is told once for each. */
    private static final Set<Object> TOLD = ConcurrentHashMap.newKeySet();

    /** Stands for a filesystem the platform does not tell apart. */
    private static final Object UNTOLD_APART = "?";

    private DurableFiles() {
    }

    /**
     * Forces a file's bytes onto the disk.
     *
     * @param file the file
     * @throws IOException when the file cannot be opened or forced
     */
    static void syncFile(final Path file) throws IOException {
        try (RandomAccessFile opened = new RandomAccessFile(file.toFile(), "rw")) {
            opened.getFD().sync();
        }
    }

    /**
     * Forces a directory's entries onto the disk. A platform that cannot open a directory for this (Windows) makes
     * a rename durable by itself, so a failure to open one is passed over, and so is the refusal of a filesystem that
     * forces no directory (see {@link #notForced}).
     *
     * @param dir the directory
     * @return whether the entries were forced
     * @throws IOException when a filesystem that forces directories failed to force this one
     */
    static boolean syncDirectory(final Path dir) throws IOException {
        if (dir == null) {
            return false;
        }
        boolean interrupted = InterruptHold.take();
        try {
            while (true) {
                final FileChannel channel;
                try {
                    channel = FileChannel.open(dir, StandardOpenOption.READ);
                } catch (final IOException cannotOpen) {
                    logger.debug("Could not open directory {} to force it to disk: {}", dir, cannotOpen.toString());
                    return false;
                }
                try {
                    channel.force(true);
                    final Object filesystem = filesystemOf(dir);
                    if (filesystem != null) {
                        FORCING.add(filesystem);
                    }
                    return true;
                } catch (final ClosedByInterruptException interruptedMeanwhile) {
                    // The interrupt closed the channel, not the disk: it is kept for the caller, and the entries are
                    // forced through a channel opened anew.
                    interrupted |= InterruptHold.take();
                } catch (final IOException cannotSync) {
                    return notForced(dir, cannotSync);
                } finally {
                    try {
                        channel.close();
                    } catch (final IOException notClosed) {
                        logger.debug("Could not close directory {} after forcing it: {}", dir, notClosed.toString());
                    }
                }
            }
        } finally {
            InterruptHold.giveBack(interrupted);
        }
    }

    /**
     * What a failed force of a directory that opened comes to. On a filesystem that has forced a directory for this
     * process the failure is the disk's: the entries may not be on it, so it is raised. On one that never has, the
     * failure is taken for the filesystem's refusal to force directories at all, which the platform words in its own
     * language and no two alike: it is passed over, and told once for the filesystem with what it means.
     *
     * @param dir     the directory
     * @param failure what forcing it raised
     * @return false, where the failure is passed over
     * @throws IOException where the filesystem forces directories
     */
    static boolean notForced(final Path dir, final IOException failure) throws IOException {
        final Object filesystem = filesystemOf(dir);
        if (filesystem != null && FORCING.contains(filesystem)) {
            throw new IOException("Could not force directory " + dir + " to disk (" + failure.getMessage()
                + "): a file created in it or renamed into it may be lost if the machine stops", failure);
        }
        if (TOLD.add(filesystem == null ? UNTOLD_APART : filesystem)) {
            logger.warn("The filesystem of {} did not force the directory to disk ({}) and has forced none so far: "
                + "it is taken to force no directory, so a file created or renamed there may be lost if the machine "
                + "stops although the file's own bytes were forced", dir, failure.toString());
        } else {
            logger.debug("Could not force directory {} to disk: {}", dir, failure.toString());
        }
        return false;
    }

    /**
     * What tells the filesystem a directory lies on from every other: the number the platform gives it, where it
     * gives one.
     *
     * @param dir the directory
     * @return the filesystem's mark, or null where the platform gives none
     */
    private static Object filesystemOf(final Path dir) {
        try {
            return Files.getAttribute(dir, "unix:dev");
        } catch (final IOException | RuntimeException unnamed) {
            return null;
        }
    }
}
