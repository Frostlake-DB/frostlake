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

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Timestamps kept close together are one object where they are equal, and the table that remembers them holds a
 * fixed number: one that many others came after is kept as itself again.
 */
public class RecentTimestampsTest {

    private static LocalDateTime stamp(final long second) {
        return LocalDateTime.of(2026, 6, 1, 0, 0, 0).plusSeconds(second).plusNanos(384_000_000);
    }

    @Test
    public void anEqualTimestampKeptAMomentAgoStandsForThisOne() {
        final LocalDateTime first = RecentTimestamps.shared(stamp(-7));
        final LocalDateTime again = stamp(-7);
        assertNotSame(first, again);
        assertSame(first, RecentTimestamps.shared(again));
        assertSame(first, RecentTimestamps.shared(stamp(-7)));
        assertEquals(stamp(-7), first);
        assertNotSame(first, RecentTimestamps.shared(stamp(-8)));
        assertNull(RecentTimestamps.shared(null));
    }

    @Test
    public void theTableRemembersAFixedNumberOfThem() {
        final LocalDateTime first = RecentTimestamps.shared(stamp(1_000_000));
        int stillFirst = 0;
        // Sixteen times as many others as the table has places: each place is taken again and again.
        for (int other = 1; other <= RecentTimestamps.PLACES * 16; other++) {
            final LocalDateTime kept = RecentTimestamps.shared(stamp(1_000_000 + other));
            assertEquals(stamp(1_000_000 + other), kept);
        }
        int remembered = 0;
        for (int other = 1; other <= RecentTimestamps.PLACES * 16; other++) {
            final LocalDateTime asked = stamp(1_000_000 + other);
            remembered += RecentTimestamps.shared(asked) != asked ? 1 : 0;
        }
        // Asked for again in the same order, at most one for each place is still the one kept before.
        assertTrue(remembered <= RecentTimestamps.PLACES, String.valueOf(remembered));
        final LocalDateTime again = stamp(1_000_000);
        stillFirst += RecentTimestamps.shared(again) == first ? 1 : 0;
        assertEquals(0, stillFirst);
        assertSame(again, RecentTimestamps.shared(stamp(1_000_000)));
    }
}
