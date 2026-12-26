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
 * When a checkpoint pays, for an engine told {@code durability.checkpointInterval=auto}. A checkpoint writes the rows
 * that are new since the one before, which the log grew with, and everything else the engine holds, and it holds every
 * statement meanwhile; so its price beyond the log's is the size of what it writes whatever changed, the state beside
 * the rows. What it spares the next start is the replay of the log since the one before. The rule weighs the two.
 *
 * <p>What a replay would cost is told two ways, and either is enough. The log's bytes tell it for loads and inserts,
 * whose rows are in the statements. They say nothing of a statement that is short and works long - an UPDATE that reads
 * a large table, a CREATE TABLE AS SELECT - so the processor time the logged statements took is counted too: a replay
 * runs them again.
 *
 * <p>The numbers are those of a table of 1 KB rows on one disk: a checkpoint writes about 120 MB a second and a replay
 * reads about 10 MB of INSERT statements a second. They need to be right to a factor of a few, not more.
 */
public class CheckpointRule {

    /** The log a running engine lets grow however small its last checkpoint was: some seconds of replay. */
    static final long LEAST_BYTES = 64L * 1024 * 1024;
    /** The work a running engine lets gather however small its last checkpoint was. */
    static final long LEAST_WORK_NANOS = 10_000_000_000L;
    /** The log may reach the last checkpoint's size divided by this. */
    static final long SHARE_OF_CHECKPOINT = 2;
    /** The gathered work may reach what writing the last checkpoint took, by its size, times this. */
    static final long TIMES_CHECKPOINT = 5;
    /** What writing a byte of a checkpoint takes. */
    static final long WRITE_NANOS_PER_BYTE = 10;
    /** What replaying a byte of the log takes. */
    static final long REPLAY_NANOS_PER_BYTE = 100;

    private long checkpointBytes;
    private long workNanos;
    /** What the log held and the work gathered when a checkpoint failed: another is tried once both have grown again. */
    private long failedAtBytes;
    private long failedAtWork;

    /**
     * How long the calling thread has worked (see {@link ThreadWork}), of use as the difference of two.
     *
     * @return the nanoseconds
     */
    public long threadWork() {
        return ThreadWork.nanos();
    }

    /**
     * Counts the processor time of a statement the log holds, or of a start that replayed what it holds.
     *
     * @param nanos the time
     */
    public synchronized void worked(final long nanos) {
        workNanos += Math.max(0L, nanos);
    }

    /**
     * Notes a checkpoint, written now or restored: what is logged from here on is weighed against it.
     *
     * @param bytes its size, without the files of rows it shares with those before it
     */
    public synchronized void checkpointed(final long bytes) {
        checkpointBytes = bytes;
        workNanos = 0L;
        failedAtBytes = 0L;
        failedAtWork = 0L;
    }

    /**
     * Notes a checkpoint that could not be written, so that it is not tried again at the end of every statement.
     *
     * @param logBytes what the log holds since the last checkpoint
     */
    public synchronized void failed(final long logBytes) {
        failedAtBytes = logBytes;
        failedAtWork = workNanos;
    }

    /**
     * Whether a running engine should write a checkpoint.
     *
     * @param logBytes what the log holds since the last checkpoint
     * @return true once the log or the work behind it has outgrown the last checkpoint
     */
    public synchronized boolean due(final long logBytes) {
        return logBytes - failedAtBytes >= Math.max(LEAST_BYTES, checkpointBytes / SHARE_OF_CHECKPOINT)
            || workNanos - failedAtWork
                >= Math.max(LEAST_WORK_NANOS, checkpointBytes * WRITE_NANOS_PER_BYTE * TIMES_CHECKPOINT);
    }

    /**
     * Whether an engine that shuts down should write a checkpoint: where replaying the log at the next start would
     * take longer than writing one takes now. Nobody waits for the engine any more, so no least amount applies.
     *
     * @param logBytes what the log holds since the last checkpoint
     * @return true where the checkpoint is the cheaper of the two
     */
    public synchronized boolean paysAtShutdown(final long logBytes) {
        return logBytes > 0
            && Math.max(workNanos, logBytes * REPLAY_NANOS_PER_BYTE) > checkpointBytes * WRITE_NANOS_PER_BYTE;
    }
}
