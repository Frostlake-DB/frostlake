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

/**
 * An outermost statement a {@link HeapGuard} watches: what its thread allocated, and how much of what the heap came to
 * hold meanwhile is laid to it. Everything but the constructor's values is written by the guard alone, under its lock.
 */
final class GuardedStatement {

    /** How much of what it allocates a statement of which nothing is known yet is taken to keep. */
    private static final double KEPT_BY_MOST = 0.1;

    private final StatementCancellation token;
    private final long sessionNumber;
    private final long threadId;
    private final int percent;
    /** What the thread had allocated when it was last looked at. */
    private long seenBytes;
    /** What the statement allocated by then. */
    private long allocatedBytes;
    /** How much of what it allocated is laid to it as held still. */
    private volatile long heldBytes;
    /** The least a collection left in the heap since the statement began. */
    private long leastUsedBytes;

    /**
     * A statement starting on this thread.
     *
     * @param token          what it is stopped by
     * @param sessionNumber  its session's number, or a negative one for none
     * @param threadId       the thread that runs it
     * @param percent        how full the heap may be before its engine wants a statement stopped
     * @param seenBytes      what the thread has allocated so far
     * @param leastUsedBytes what the last collection before it left in the heap
     */
    GuardedStatement(final StatementCancellation token, final long sessionNumber, final long threadId,
                     final int percent, final long seenBytes, final long leastUsedBytes) {
        this.token = token;
        this.sessionNumber = sessionNumber;
        this.threadId = threadId;
        this.percent = percent;
        this.seenBytes = seenBytes;
        this.leastUsedBytes = leastUsedBytes;
    }

    StatementCancellation token() {
        return token;
    }

    long sessionNumber() {
        return sessionNumber;
    }

    long threadId() {
        return threadId;
    }

    int percent() {
        return percent;
    }

    long heldBytes() {
        return heldBytes;
    }

    /**
     * Takes note of what the thread has allocated by now.
     *
     * @param nowBytes the thread's count, negative where it has none any more
     * @return what it allocated since the last look
     */
    long allocatedSince(final long nowBytes) {
        final long since = Math.max(0, nowBytes - seenBytes);
        seenBytes = Math.max(seenBytes, nowBytes);
        return since;
    }

    /**
     * How much of what the statement allocates stays, by what it did so far: near 1 for one that keeps what it
     * allocates, near 0 for one that allocated much of which nothing stayed, and {@link #KEPT_BY_MOST} for one that has
     * allocated little yet, so that a large one that has shown itself is not hidden by every query that begins.
     *
     * @param unknownBytes how much a statement must allocate before that says something of it
     * @return the share
     */
    double keeps(final long unknownBytes) {
        return (heldBytes + KEPT_BY_MOST * unknownBytes) / (allocatedBytes + (double) unknownBytes);
    }

    /**
     * Lays a part of the heap's growth to the statement.
     *
     * @param allocated what it allocated since the last look
     * @param grown     what of the growth is laid to it, at most what it allocated
     * @return what was laid to it
     */
    long grew(final long allocated, final long grown) {
        final long laid = Math.min(allocated, grown);
        allocatedBytes += allocated;
        heldBytes += laid;
        return laid;
    }

    /** Leaves the statement a share of what it was thought to hold, the heap having shrunk. */
    void shrank(final double share) {
        heldBytes = (long) (heldBytes * share);
    }

    /**
     * Takes note of what a collection left in the heap: the statement holds no more than the heap has grown since the
     * least it held in the statement's time.
     */
    void left(final long usedBytes) {
        leastUsedBytes = Math.min(leastUsedBytes, usedBytes);
        heldBytes = Math.min(heldBytes, usedBytes - leastUsedBytes);
    }
}
