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

package dev.frostlake.http.streaming;

/**
 * What became of one batch of rows: how many were read, how many the table took, how many were rejected, and the
 * sentence of the last rejection.
 */
public final class StreamingLoadResult {

    private long parsed;
    private long inserted;
    private long rejected;
    private String lastError;

    /** Counts a row read from the batch. */
    void read() {
        parsed++;
    }

    /**
     * Counts rows the table took.
     *
     * @param rows how many
     */
    void took(final long rows) {
        inserted += rows;
    }

    /**
     * Counts a rejected row.
     *
     * @param error why it was rejected
     */
    void rejected(final String error) {
        rejected++;
        lastError = error;
    }

    /** How many rows the batch held. */
    public long parsed() {
        return parsed;
    }

    /** How many rows the table took. */
    public long inserted() {
        return inserted;
    }

    /** How many rows were rejected. */
    public long rejected() {
        return rejected;
    }

    /** The sentence of the last rejection, or null where no row was rejected. */
    public String lastError() {
        return lastError;
    }
}
