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

package dev.frostlake.values;

import java.time.LocalDateTime;

/**
 * The timestamps kept last, so that rows which hold an equal one hold the same object: the rows of a load are
 * stamped with the moment of their batch, and the rows read from one scan with the moment it ran, a few values
 * over many rows, each of which would else keep a timestamp of its own.
 *
 * <p>A timestamp never changes, so one found here is safe to hold in any number of rows; a place read while
 * another thread writes it holds one whole timestamp or the other. The table holds a fixed number of them and is
 * never searched: a timestamp stands where its hash puts it until another takes the place.
 */
public final class RecentTimestamps {

    /** How many timestamps are remembered. */
    static final int PLACES = 1 << 12;

    private static final LocalDateTime[] RECENT = new LocalDateTime[PLACES];

    private RecentTimestamps() {
    }

    /**
     * A timestamp to keep: the equal one kept a moment ago where there is one, else the timestamp itself, which
     * is remembered for the next.
     *
     * @param stamp a timestamp, or null
     * @return an equal timestamp, the same object for equal timestamps kept close together; null for null
     */
    public static LocalDateTime shared(final LocalDateTime stamp) {
        if (stamp == null) {
            return null;
        }
        final int hash = stamp.hashCode();
        final int at = (hash ^ (hash >>> 12) ^ (hash >>> 22)) & (PLACES - 1);
        final LocalDateTime recent = RECENT[at];
        if (recent != null && recent.equals(stamp)) {
            return recent;
        }
        RECENT[at] = stamp;
        return stamp;
    }
}
