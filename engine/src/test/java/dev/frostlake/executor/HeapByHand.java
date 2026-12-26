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
package dev.frostlake.executor;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A heap whose collections, clock and threads' allocations a test says itself. */
final class HeapByHand implements HeapSource {

    /** The heap's size: a thousand, so that a number is a tenth of a percent. */
    static final long MAX = 1000L * 1024 * 1024;

    private final Map<Long, Long> allocated = new ConcurrentHashMap<Long, Long>();
    private volatile long now;

    @Override
    public boolean tells() {
        return true;
    }

    @Override
    public void look(final HeapGuard guard) {
        // The test tells the guard itself.
    }

    @Override
    public long allocatedBytes(final long threadId) {
        final Long bytes = allocated.get(Long.valueOf(threadId));
        return bytes == null ? 0 : bytes.longValue();
    }

    @Override
    public long usedBytes() {
        return 0;
    }

    @Override
    public long nowMillis() {
        return now;
    }

    /** A thread allocates this many megabytes more. */
    void allocates(final long threadId, final long megabytes) {
        allocated.put(Long.valueOf(threadId), Long.valueOf(allocatedBytes(threadId) + megabytes * 1024 * 1024));
    }

    /** Time passes. */
    void passes(final long millis) {
        now += millis;
    }

    /** A collection beginning now leaves this many megabytes of the thousand; a whole one only what is in use. */
    void leaves(final HeapGuard guard, final long megabytes, final boolean whole) {
        now++;
        guard.collected(new HeapReading(megabytes * 1024 * 1024, MAX, whole, now));
        now++;
    }
}
