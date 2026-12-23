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
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forcing files and directories' entries onto the disk. A file created, or renamed into place, is durable only once the
 * directory naming it is: a crash before that may lose the name although the file's bytes were forced.
 *
 * <p>A thread whose interrupt flag is set forces them as any other does (see {@link InterruptHold}): a file through
 * its descriptor, which an interrupt cannot close, and a directory, which only a channel opens, with the flag taken
 * down and again when an interrupt arriving meanwhile closed the channel under it.
 */
final class DurableFiles {

    private static final Logger logger = LoggerFactory.getLogger(DurableFiles.class);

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
     * a rename durable by itself, so a failure to open one is passed over.
     *
     * @param dir the directory
     * @return whether the entries were forced
     */
    static boolean syncDirectory(final Path dir) {
        if (dir == null) {
            return false;
        }
        boolean interrupted = InterruptHold.take();
        try {
            while (true) {
                try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
                    channel.force(true);
                    return true;
                } catch (final ClosedByInterruptException interruptedMeanwhile) {
                    // The interrupt closed the channel, not the disk: it is kept for the caller, and the entries are
                    // forced through a channel opened anew.
                    interrupted |= InterruptHold.take();
                } catch (final IOException cannotSync) {
                    logger.debug("Could not force directory {} to disk: {}", dir, cannotSync.getMessage());
                    return false;
                }
            }
        } finally {
            InterruptHold.giveBack(interrupted);
        }
    }
}
