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

package dev.frostlake.metastore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What COPY has loaded into one table: the files a COPY of it skips unless FORCE = TRUE, and one record of each file a
 * completed COPY read, errors or not, which LOAD_HISTORY and COPY_HISTORY list (documented). Both belong to the table
 * and not to its name: they stay with it through a rename, a move and a SWAP WITH, wait with a dropped version for its
 * UNDROP, and are none of a table's that takes the name later. TRUNCATE empties them. Statements of several sessions
 * read and write them at once.
 */
public final class TableLoads {

    private final Set<String> files = new HashSet<>();
    private final List<LoadRecord> records = new ArrayList<>();

    /**
     * Notes the files a committed COPY loaded.
     *
     * @param fileKeys their load keys
     */
    public synchronized void addFiles(final Collection<String> fileKeys) {
        files.addAll(fileKeys);
    }

    /**
     * Records what a committed COPY did with each file it read.
     *
     * @param loads the records, in the order the files were read
     */
    public synchronized void addRecords(final Collection<LoadRecord> loads) {
        records.addAll(loads);
    }

    /**
     * Follows a stage whose files moved with a rename of it, of its schema or of its database: the files loaded from
     * it stay loaded under the keys they have there now.
     *
     * @param oldPrefix what the load keys of the stage's files began with
     * @param newPrefix what they begin with now
     */
    public synchronized void stageMoved(final String oldPrefix, final String newPrefix) {
        final List<String> moved = new ArrayList<>();
        for (final String file : files) {
            if (file.startsWith(oldPrefix)) {
                moved.add(file);
            }
        }
        for (final String file : moved) {
            files.remove(file);
            files.add(newPrefix + file.substring(oldPrefix.length()));
        }
    }

    /** Whether no file is noted as loaded. */
    public synchronized boolean holdsNoFile() {
        return files.isEmpty();
    }

    /** Forgets every file and every record, as TRUNCATE does. */
    public synchronized void clear() {
        files.clear();
        records.clear();
    }

    /** The load keys of the files loaded: a copy. */
    public synchronized List<String> files() {
        return new ArrayList<>(files);
    }

    /** The records, oldest first: a copy. */
    public synchronized List<LoadRecord> records() {
        return new ArrayList<>(records);
    }
}
