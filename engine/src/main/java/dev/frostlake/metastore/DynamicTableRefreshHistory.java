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
import java.util.concurrent.locks.LockSupport;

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
    /** The start handed out last (see {@link #startOfNext}), or null before any. */
    private Instant lastStart;

    /** Record a refresh that ran; the ones kept longer than {@link #KEPT_FOR} go. */
    public synchronized void add(final DynamicTableRefreshRecord record) {
        records.add(record);
        final Instant kept = record.getStart().minus(KEPT_FOR);
        while (records.size() > KEPT || records.get(0).getStart().isBefore(kept)) {
            records.remove(0);
        }
    }

    /**
     * The moment a refresh beginning now starts at: never in the millisecond of the last recorded refresh's start,
     * so a listing ordered by start time tells the refreshes in the order they ran. A refresh that begins before the
     * clock has left that millisecond waits out the rest of it, so no start lies ahead of the clock and a history
     * read right after lists it.
     *
     * @param now the clock's reading
     * @return the start of the refresh
     */
    public synchronized Instant startOfNext(final Instant now) {
        // The start handed out last counts as a recorded one does: a refresh that computes with the engine let go
        // is recorded when it is published, after refreshes that began later.
        Instant last = lastStart;
        if (!records.isEmpty()) {
            final Instant recorded = records.get(records.size() - 1).getStart();
            last = last == null || recorded.isAfter(last) ? recorded : last;
        }
        Instant reading = now;
        if (last != null) {
            final Instant floor = last.truncatedTo(ChronoUnit.MILLIS).plusMillis(1);
            while (reading.isBefore(floor)) {
                LockSupport.parkNanos(Duration.between(reading, floor).toNanos());
                reading = Instant.now();
            }
        }
        lastStart = reading;
        return reading;
    }

    /**
     * The moment a refresh starts at that a replay of the write-ahead log runs again with the statement that ran it: the
     * statement's own instant, or past the last recorded refresh's start where that is not before it. The history
     * then lists it among the refreshes the log brings back as it listed it when it first ran.
     *
     * @param statement the instant the replayed statement first ran at
     * @return the start of the refresh
     */
    public synchronized Instant startOfReplayed(final Instant statement) {
        if (records.isEmpty()) {
            return statement;
        }
        final Instant floor = records.get(records.size() - 1).getStart().truncatedTo(ChronoUnit.MILLIS).plusMillis(1);
        return statement.isBefore(floor) ? floor : statement;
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
