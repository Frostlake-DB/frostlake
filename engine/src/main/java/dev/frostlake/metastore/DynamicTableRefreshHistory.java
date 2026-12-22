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

import dev.frostlake.metastore.model.DynamicTableRefreshRecord;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * The refreshes of the account's dynamic tables, oldest first, each under the name its table held when it ran
 * (live-verified): the history outlives the table, so the refreshes of a table replaced, dropped, undropped or renamed
 * stay listed under the name they ran under, and a table made again by that name, of any kind, reads them too. Kept
 * for seven days past each refresh's data timestamp (documented), as many as one listing of it may ask for, and saved
 * with the engine's state.
 */
public final class DynamicTableRefreshHistory {

    /** How many refreshes the history keeps, as many as one listing of it may ask for. */
    public static final int KEPT = 10000;

    /** How long past its data timestamp a refresh is kept. */
    public static final Duration KEPT_FOR = Duration.ofDays(7);

    private final List<DynamicTableRefreshRecord> records = new ArrayList<DynamicTableRefreshRecord>();

    /** Record a refresh that ran; the ones kept longer than {@link #KEPT_FOR} go. */
    public synchronized void add(final DynamicTableRefreshRecord record) {
        records.add(record);
        final Instant kept = record.getStart().minus(KEPT_FOR);
        while (records.size() > KEPT || records.get(0).getStart().isBefore(kept)) {
            records.remove(0);
        }
    }

    /**
     * The moment a refresh beginning now starts at: a millisecond past the last recorded refresh's start when the
     * clock has not moved on that far, so no two refreshes of the history start in one millisecond and a listing
     * ordered by start time tells them in the order they ran.
     *
     * @param now the clock's reading
     * @return the start of the refresh
     */
    public synchronized Instant startOfNext(final Instant now) {
        if (records.isEmpty()) {
            return now;
        }
        final Instant floor = records.get(records.size() - 1).getStart().truncatedTo(ChronoUnit.MILLIS).plusMillis(1);
        return now.isBefore(floor) ? floor : now;
    }

    /**
     * Puts back the refreshes a snapshot of the engine's state saved, in place of any kept.
     *
     * @param restored the refreshes, oldest first
     */
    public synchronized void restore(final List<DynamicTableRefreshRecord> restored) {
        records.clear();
        records.addAll(restored);
    }

    /** Every refresh kept, oldest first. */
    public synchronized List<DynamicTableRefreshRecord> records() {
        return new ArrayList<DynamicTableRefreshRecord>(records);
    }
}
