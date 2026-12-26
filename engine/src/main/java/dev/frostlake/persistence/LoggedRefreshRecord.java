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

/**
 * What the write-ahead log keeps of one refresh of a dynamic table: what the refresh published, as the executor
 * writes it, with its rows in it or in a file beside the log that the record names; and how many records the log took
 * between the refresh's look at its inputs and its publication, which tells a replay where among the records the
 * inputs stood as the refresh read them.
 */
public final class LoggedRefreshRecord {

    private final int lag;
    private final byte[] refresh;
    private final String rowsRef;

    /**
     * @param lag     how many transaction and refresh records the log took between the look and this record
     * @param refresh the refresh, as the executor writes it
     * @param rowsRef the name of the file beside the log that holds the refresh's rows, or null
     */
    public LoggedRefreshRecord(final int lag, final byte[] refresh, final String rowsRef) {
        this.lag = lag;
        this.refresh = refresh;
        this.rowsRef = rowsRef;
    }

    /** How many transaction and refresh records the log took between the refresh's look and this record. */
    public int getLag() {
        return lag;
    }

    /** The refresh, as the executor wrote it. */
    public byte[] getRefresh() {
        return refresh;
    }

    /** The name of the file beside the log that holds the refresh's rows, or null where the record holds them. */
    public String getRowsRef() {
        return rowsRef;
    }
}
