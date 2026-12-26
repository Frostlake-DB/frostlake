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

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;

/** A write-ahead log on a disk that refuses what a test tells it to refuse. */
final class RefusingLog extends WriteAheadLog {

    private volatile boolean refusesForce;
    private volatile boolean refusesCorrections;

    RefusingLog(final Path path) throws IOException {
        super(path, Instant.now());
    }

    /** Whether what was written cannot be forced to disk. */
    void refuseForce(final boolean refuses) {
        refusesForce = refuses;
    }

    /** Whether the file can neither be cut nor changed in place. */
    void refuseCorrections(final boolean refuses) {
        refusesCorrections = refuses;
    }

    @Override
    void force(final FileOutputStream file) throws IOException {
        if (refusesForce) {
            throw new IOException("The disk is full");
        }
        super.force(file);
    }

    @Override
    void cutAt(final long end) throws IOException {
        if (refusesCorrections) {
            throw new IOException("Read-only file system");
        }
        super.cutAt(end);
    }

    @Override
    void markTakenBack(final long start) throws IOException {
        if (refusesCorrections) {
            throw new IOException("Read-only file system");
        }
        super.markTakenBack(start);
    }
}
