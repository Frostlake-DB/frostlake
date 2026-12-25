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

import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;
import dev.frostlake.values.VariantValue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The memory budget of the outermost statement running on this thread: what its intermediate results may hold
 * together, {@code query.memory.limitMb}. Every row list the engine builds for a query lies in the one heap all
 * sessions share, so a statement that builds too much fails them all; under a budget it is the one refused.
 *
 * <p>What is counted is an estimate of the rows a statement holds as it runs. An operator that builds rows - a
 * join, a projection, a grouping, a generator, a set operation - {@link #charge(Row) charges} each row as it makes
 * it, so that a product that would never fit is refused while it grows; when a pipeline's stage ends, what the
 * stage charged is replaced by the estimate of its output, and the output of the stage before it, which nothing
 * reads any more, is released. A stage that only filters or orders rows holds the rows it was given and is counted
 * for its list alone. A row's size is estimated from its values, a list's from a sample of its rows.
 *
 * <p>One is pinned per outermost statement, as its cancellation is; a statement of an engine with no limit pins
 * none, and every call here then answers at once.
 */
public final class QueryMemory {

    private static final long BYTES_PER_MB = 1024L * 1024L;
    /** A row and the list of its values, before the values. */
    private static final long ROW_BYTES = 72;
    /** A reference to a row or a value in a list. */
    private static final long REFERENCE_BYTES = 8;
    /** The rows of a list an estimate reads. */
    private static final int SAMPLE = 64;
    /** The rows charged one by one before every {@link #SAMPLE}th stands for those between. */
    private static final int COUNTED_SINGLY = 64;

    private static final ThreadLocal<QueryMemory> PINNED = new ThreadLocal<QueryMemory>();

    private final long limit;
    private long held;
    private long charges;
    private boolean exceeded;

    private QueryMemory(final long limit) {
        this.limit = limit;
    }

    /**
     * Pins the budget of the outermost statement starting on this thread.
     *
     * @param config the engine's configuration, which says the limit
     * @return what was pinned before, to put back with {@link #end}
     */
    static QueryMemory begin(final EngineConfig config) {
        final QueryMemory displaced = PINNED.get();
        final long megabytes = config == null ? 0 : config.getQueryMemoryLimitMb();
        if (megabytes > 0) {
            PINNED.set(new QueryMemory(megabytes * BYTES_PER_MB));
        } else {
            PINNED.remove();
        }
        return displaced;
    }

    /** Puts back what {@link #begin} displaced. */
    static void end(final QueryMemory displaced) {
        if (displaced == null) {
            PINNED.remove();
        } else {
            PINNED.set(displaced);
        }
    }

    /** Whether the statement running on this thread has a budget. */
    public static boolean isLimited() {
        return PINNED.get() != null;
    }

    /** What the statement holds by now, to come back to with {@link #settle}; 0 with no budget. */
    public static long mark() {
        final QueryMemory budget = PINNED.get();
        return budget == null ? 0 : budget.held;
    }

    /**
     * Charges a row an operator has just built. The first rows are estimated each, then one in {@link #SAMPLE}
     * stands for the rows around it.
     *
     * @param row the row
     * @throws QueryMemoryExceededException when the statement holds more than its budget
     */
    public static void charge(final Row row) {
        final QueryMemory budget = PINNED.get();
        if (budget == null) {
            return;
        }
        final long count = budget.charges++;
        if (count < COUNTED_SINGLY) {
            budget.add(bytesOf(row));
        } else if (count % SAMPLE == 0) {
            budget.add(SAMPLE * bytesOf(row));
        }
    }

    /**
     * {@link #charge(Row)}, answering the row: for where a row is made as it is kept.
     *
     * @param row the row an operator has just built
     * @return the row
     */
    public static Row charged(final Row row) {
        charge(row);
        return row;
    }

    /**
     * Ends a pipeline's stage: what the stage charged while it ran is replaced by the estimate of its output, and
     * the output of the stage before it is released. An output whose rows are the rows the stage was given - a
     * filter's, an ordering's, a scan's of a relation in hand - is counted for its list alone.
     *
     * @param mark   what {@link #mark} answered before the stage ran
     * @param before what the stage before it was settled at, which is released
     * @param given  the rows the stage was given
     * @param output the stage's output
     * @param inHand whether the stage hands on a relation already in hand - a table's rows, or those of a query
     *               counted as it ran
     * @return what the output is counted as, to release when the next stage ends
     * @throws QueryMemoryExceededException when the statement holds more than its budget
     */
    public static long settle(final long mark, final long before, final List<Row> given, final List<Row> output,
                              final boolean inHand) {
        final QueryMemory budget = PINNED.get();
        if (budget == null) {
            return 0;
        }
        if (budget.exceeded) {
            throw budget.refusal();
        }
        final long counted = output == given ? 0
            : inHand || passesOn(given, output) ? REFERENCE_BYTES * output.size() : estimate(output);
        budget.held = Math.max(0, mark - before);
        budget.add(counted);
        return counted;
    }

    /** Whether the rows of an output, by a sample of them, are among the rows the stage was given. */
    private static boolean passesOn(final List<Row> given, final List<Row> output) {
        final int size = output.size();
        if (size == 0 || given == null || given.size() < size) {
            return false;
        }
        final Map<Row, Boolean> sampled = new IdentityHashMap<Row, Boolean>();
        final int step = Math.max(1, size / SAMPLE);
        for (int i = 0; i < size; i += step) {
            sampled.put(output.get(i), Boolean.TRUE);
        }
        int wanted = sampled.size();
        for (int i = 0; i < given.size() && wanted > 0; i++) {
            if (sampled.remove(given.get(i)) != null) {
                wanted--;
            }
        }
        return wanted == 0;
    }

    /** Releases what a pipeline's last stage was settled at: its output is the caller's now. */
    public static void release(final long counted) {
        final QueryMemory budget = PINNED.get();
        if (budget != null) {
            budget.held = Math.max(0, budget.held - counted);
        }
    }

    private void add(final long bytes) {
        held += bytes;
        if (held > limit) {
            exceeded = true;
            throw refusal();
        }
    }

    private QueryMemoryExceededException refusal() {
        return new QueryMemoryExceededException("Query exceeded its memory budget: its intermediate results hold"
            + " about " + Math.max(held, limit) / BYTES_PER_MB + " MB, and " + EngineConfig.PROP_QUERY_MEMORY_LIMIT_MB
            + " allows a statement " + limit / BYTES_PER_MB + " MB.");
    }

    /**
     * The bytes a list of rows holds that is kept after its statement, from a sample of its rows: as
     * {@link #estimate}, but with every semi-structured value read for its own size, which for a list of documents is
     * nearly all of it.
     *
     * @param rows the rows
     * @return the bytes, about
     */
    static long keptBytes(final List<Row> rows) {
        final int size = rows.size();
        if (size == 0) {
            return 0;
        }
        final int step = Math.max(1, size / SAMPLE);
        long sampled = 0;
        int read = 0;
        for (int i = 0; i < size; i += step) {
            final Row row = rows.get(i);
            sampled += bytesOf(row);
            for (int c = 0; row != null && c < row.getValues().size(); c++) {
                final Object value = row.getValues().get(c);
                if (value instanceof VariantValue) {
                    sampled += ((VariantValue) value).heldBytes();
                }
            }
            read++;
        }
        return REFERENCE_BYTES * size + sampled / read * size;
    }

    /** The bytes a list of rows holds, from a sample of its rows. */
    static long estimate(final List<Row> rows) {
        final int size = rows.size();
        if (size == 0) {
            return 0;
        }
        final int step = Math.max(1, size / SAMPLE);
        long sampled = 0;
        int read = 0;
        for (int i = 0; i < size; i += step) {
            sampled += bytesOf(rows.get(i));
            read++;
        }
        return REFERENCE_BYTES * size + sampled / read * size;
    }

    /** The bytes a row holds, by its values. */
    static long bytesOf(final Row row) {
        if (row == null) {
            return 0;
        }
        final List<Object> values = row.getValues();
        long bytes = ROW_BYTES + REFERENCE_BYTES * values.size();
        for (int i = 0; i < values.size(); i++) {
            bytes += bytesOfValue(values.get(i));
        }
        return bytes;
    }

    private static long bytesOfValue(final Object value) {
        if (value == null || value instanceof Boolean) {
            return 0;
        }
        if (value instanceof String) {
            return 40 + ((String) value).length();
        }
        if (value instanceof Long || value instanceof Integer || value instanceof Double) {
            return 24;
        }
        if (value instanceof BigDecimal || value instanceof BigInteger) {
            return 64;
        }
        if (value instanceof byte[]) {
            return 16 + ((byte[]) value).length;
        }
        if (value instanceof Collection) {
            return 64 + 48L * ((Collection<?>) value).size();
        }
        if (value instanceof Map) {
            return 64 + 96L * ((Map<?, ?>) value).size();
        }
        return 48;
    }
}
