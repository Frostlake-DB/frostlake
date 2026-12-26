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

import java.util.List;
import java.util.Locale;

/** What an engine found in its data directory as it started, for the one line a start says about it. */
public final class RestoredData {

    private final String directory;
    private final String checkpoint;
    private final int records;
    private final int tables;
    private final long rows;
    private final long millis;
    private final List<WalReplayFailure> failures;

    /**
     * @param directory  the data directory
     * @param checkpoint the checkpoint restored, or null for none
     * @param records    how many records the log held after it
     * @param tables     how many tables the engine holds now
     * @param rows       how many rows they hold
     * @param millis     how long restoring took
     * @param failures   what could not be restored
     */
    public RestoredData(final String directory, final String checkpoint, final int records, final int tables,
                        final long rows, final long millis, final List<WalReplayFailure> failures) {
        this.directory = directory;
        this.checkpoint = checkpoint;
        this.records = records;
        this.tables = tables;
        this.rows = rows;
        this.millis = millis;
        this.failures = failures;
    }

    /**
     * Where the data is, how much was restored and how long it took, in one line.
     *
     * @return the line
     */
    public String summary() {
        if (checkpoint == null && records == 0) {
            return "Data directory " + directory + ": nothing to restore yet; what is committed from now on is kept"
                + " there";
        }
        final StringBuilder told = new StringBuilder("Data directory ").append(directory).append(": restored ")
            .append(counted(tables, "table")).append(" with ").append(counted(rows, "row")).append(" in ")
            .append(String.format(Locale.ROOT, "%.1f", Double.valueOf(millis / 1000.0))).append(" s, from ");
        if (checkpoint != null) {
            told.append("checkpoint ").append(checkpoint).append(" and ");
        }
        return told.append(counted(records, "log record")).toString();
    }

    /**
     * What could not be restored and where it is kept, in one line.
     *
     * @return the line, or null where everything was restored
     */
    public String warning() {
        if (failures.isEmpty()) {
            return null;
        }
        boolean inLog = false;
        for (final WalReplayFailure failure : failures) {
            inLog |= failure.getRecordIndex() >= 0;
        }
        return "Data directory " + directory + ": " + counted(failures.size(), "failure") + " while restoring, and what"
            + " failed is not part of the data served; the first: " + failures.get(0)
            + (inLog ? ". The log still holds it: a later start tries again, and the log is copied to a wal.log.damaged"
                + " file in the directory before a checkpoint cuts it" : "");
    }

    private static String counted(final long count, final String what) {
        return String.format(Locale.ROOT, "%,d ", Long.valueOf(count)) + what + (count == 1 ? "" : "s");
    }
}
