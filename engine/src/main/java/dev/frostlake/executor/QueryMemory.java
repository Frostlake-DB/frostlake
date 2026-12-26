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
import dev.frostlake.executor.procedural.ResultSetVariable;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import dev.frostlake.values.VariantValue;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The memory budget of the outermost statement running on this thread: what it may hold together,
 * {@code query.memory.limitMb}. Every row list the engine builds for a query lies in the one heap all sessions share,
 * so a statement that builds too much fails them all; under a budget it is the one refused.
 *
 * <p>What is counted is an estimate of what a statement holds beside its tables, by what lets it go:
 * <ul>
 *   <li><b>A pipeline's stage</b> {@link #charge(Row, Row) charges} each row as it makes it, so that a product that
 *       would never fit is refused while it grows. A row is counted for itself and for the values it does not share
 *       with the row it was made from, the row before it or, for a large value, any row of the stage; a joined row has
 *       no value of its own. What a stage {@link #gather(Object, Row) gathers} for its rows - a group's values, the
 *       keys met - is let go with it. When the stage ends its output takes the place of what it charged and of the
 *       output of the stage before (see {@link #settle}): its rows, and the values the stages made that it still
 *       holds.</li>
 *   <li><b>A relation</b> - a derived table, a table function's rows - is kept until the pipeline that reads it ends,
 *       which then counts for its own output alone ({@link #handOn}).</li>
 *   <li><b>An expression</b> counts the large values it makes on the way to its own ({@link #made}), and lets go with
 *       its end of whatever computing it built ({@link #backTo}), but for the answer of a subquery that is
 *       {@link #keep kept} for the rows to come.</li>
 *   <li><b>A block's statement</b> lets go of everything but the block's variables and cursors
 *       ({@link #endBlockStatement}).</li>
 * </ul>
 *
 * <p>A number or a short text is counted by one row in {@link #SAMPLE}, a value that may be large each time one is made.
 *
 * <p>One budget is pinned per outermost statement, as its cancellation is; a statement of an engine with no limit pins
 * none, and every call here then answers at once.
 */
public final class QueryMemory {

    private static final long BYTES_PER_MB = 1024L * 1024L;
    /** The rows of a list an estimate reads. */
    private static final int SAMPLE = 64;
    /** The rows charged one by one before every {@link #SAMPLE}th stands for those between. */
    private static final int COUNTED_SINGLY = 64;
    /** How many short values of sampled rows a stage remembers. */
    private static final int REMEMBERED = 4096;
    /** Values that take less than this together are not weighed again when a stage or a pipeline ends. */
    private static final long WEIGHED_AGAIN = 256 * 1024L;

    /** The documents of a list weighed one by one before one in {@link #DOCUMENTS_FOR_ONE} stands for the others. */
    private static final int DOCUMENTS_WEIGHED = 512;
    private static final int DOCUMENTS_FOR_ONE = 16;

    /** The text from which on what it is cut into is counted ahead. */
    private static final int PARTS_COUNTED_FROM = 16 * 1024;
    /** What parsing a text takes for each of its characters: the text as the lexer reads it, its tokens, their value. */
    private static final long READING_BYTES = 4;
    /** What a short part of a text takes beside its characters. */
    private static final long PART_BYTES = 40;

    private static final ThreadLocal<QueryMemory> PINNED = new ThreadLocal<QueryMemory>();
    /**
     * Whether any engine of the process has run a statement under a budget, which each thread that runs one sets for
     * itself first: what the calls of a process with no limit read alone.
     */
    private static boolean everLimited;

    private final long limit;
    private MemoryMark now = new MemoryMark();
    /** What the statement holds by now, everything of {@link #now} and the variables. */
    private long held;
    /** What the variables and the open cursors of the running blocks hold. */
    private long variables;
    /** What each result a variable or a cursor holds was counted as when it was assigned. */
    private Map<List<Row>, Long> results = Collections.emptyMap();
    private boolean exceeded;

    private QueryMemory(final long limit) {
        this.limit = limit;
    }

    private static QueryMemory pinned() {
        return everLimited ? PINNED.get() : null;
    }

    /**
     * Pins the budget of the outermost statement starting on this thread.
     *
     * @param config the engine's configuration, which says the limit
     * @return what was pinned before, to put back with {@link #end}
     */
    static QueryMemory begin(final EngineConfig config) {
        final QueryMemory displaced = pinned();
        final long megabytes = config == null ? 0 : config.getQueryMemoryLimitMb();
        if (megabytes > 0) {
            everLimited = true;
            PINNED.set(new QueryMemory(megabytes * BYTES_PER_MB));
        } else if (displaced != null) {
            PINNED.remove();
        }
        return displaced;
    }

    /** Puts back what {@link #begin} displaced. */
    static void end(final QueryMemory displaced) {
        if (displaced != null) {
            PINNED.set(displaced);
        } else if (everLimited) {
            PINNED.remove();
        }
    }

    /** Whether the statement running on this thread has a budget. */
    public static boolean isLimited() {
        return pinned() != null;
    }

    /**
     * What the statement holds by now, to come back to.
     *
     * @return the mark, or null with no budget
     */
    public static MemoryMark mark() {
        final QueryMemory budget = pinned();
        return budget == null ? null : budget.marked();
    }

    private MemoryMark marked() {
        final MemoryMark mark = new MemoryMark();
        mark.rows = now.rows;
        mark.values = now.values;
        mark.state = now.state;
        mark.pinned = now.pinned;
        mark.kept = now.kept;
        mark.passing = now.passing;
        mark.relations = now.relations;
        mark.charges = now.charges;
        mark.counted = now.counted;
        mark.sampled = now.sampled;
        mark.last = now.last;
        return mark;
    }

    /**
     * Starts a pipeline's stage, which counts its rows and its large values from the first.
     *
     * @return what the statement holds before it, to hand to {@link #settle}, or null with no budget
     */
    public static MemoryMark beginStage() {
        final QueryMemory budget = pinned();
        if (budget == null) {
            return null;
        }
        final MemoryMark mark = budget.marked();
        budget.now.charges = 0;
        budget.now.counted = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>(4));
        budget.now.sampled = null;
        budget.now.last = null;
        return mark;
    }

    /**
     * Starts what a stage gathers for one of its rows - a group's values, a frame's - which it lets go together with
     * {@link #backTo}.
     *
     * @return what the statement holds before it, or null with no budget
     */
    public static MemoryMark beginGathering() {
        final QueryMemory budget = pinned();
        if (budget == null) {
            return null;
        }
        final MemoryMark mark = budget.marked();
        budget.now.charges = 0;
        budget.now.counted = null;
        return mark;
    }

    /**
     * Starts computing an expression, whose subqueries' answers may be {@link #keep kept}.
     *
     * @return what the statement holds before it, to come {@link #backTo back to}, or null with no budget
     */
    public static MemoryMark beginExpression() {
        final QueryMemory budget = pinned();
        if (budget == null) {
            return null;
        }
        final MemoryMark mark = budget.marked();
        budget.now.relations = budget.now.pinned;
        return mark;
    }

    /**
     * Lets go of everything counted since a mark but the subquery answers kept for the rows to come: what an
     * expression built to compute its value, what one left row's lateral relation held once it is joined.
     *
     * @param mark the mark, or null with no budget
     */
    public static void backTo(final MemoryMark mark) {
        final QueryMemory budget = mark == null ? null : pinned();
        if (budget != null) {
            budget.restore(mark, budget.now.kept);
        }
    }

    /** Comes back to a mark, holding this much of kept answers. */
    private void restore(final MemoryMark mark, final long kept) {
        now.rows = mark.rows;
        now.values = mark.values;
        now.state = mark.state;
        now.pinned = mark.pinned;
        now.passing = mark.passing;
        now.kept = kept;
        now.relations = mark.relations;
        now.charges = mark.charges;
        now.counted = mark.counted;
        now.sampled = mark.sampled;
        now.last = mark.last;
        held = now.withoutKept() + kept + variables;
    }

    /**
     * Charges a row a stage has just built.
     *
     * @param row  the row
     * @param from the row whose values it may share, or null where every value is its own
     * @return the row
     * @throws QueryMemoryExceededException when the statement holds more than its budget
     */
    public static Row charge(final Row row, final Row from) {
        final QueryMemory budget = pinned();
        if (budget != null) {
            budget.chargeRow(row, from);
        }
        return row;
    }

    /**
     * {@link #charge(Row, Row)} for a row whose every value belongs to rows held already: a joined row, a row that
     * picks columns of another.
     *
     * @param row the row
     * @return the row
     */
    public static Row chargeShared(final Row row) {
        final QueryMemory budget = pinned();
        if (budget != null) {
            final long bytes = HeldBytes.ofRow(row.size());
            budget.now.rows += bytes;
            budget.now.charges++;
            budget.add(bytes);
        }
        return row;
    }

    /**
     * {@link #charge(Row, Row)} for a row made of a list of values held already, some of them converted.
     *
     * @param row  the row
     * @param from the values
     * @return the row
     */
    public static Row chargeMade(final Row row, final List<Object> from) {
        return pinned() == null ? row : charge(row, Row.of(from));
    }

    private void chargeRow(final Row row, final Row from) {
        final int width = row.size();
        final long count = now.charges++;
        final int weight = count < COUNTED_SINGLY ? 1 : count % SAMPLE == 0 ? SAMPLE : 0;
        final long before = now.rows + now.values;
        now.rows += HeldBytes.ofRow(width);
        final Row last = now.last;
        for (int i = 0; i < width; i++) {
            final Object value = row.getValue(i);
            if (value == null) {
                continue;
            }
            if (HeldBytes.mayBeLarge(value)) {
                if (!(last != null && i < last.size() && last.getValue(i) == value) && !holds(from, i, value)) {
                    now.values += countOnce(value);
                }
            } else if (weight > 0 && !(last != null && i < last.size() && last.getValue(i) == value)
                    && !holds(from, i, value) && !metBefore(value)) {
                now.values += weight * HeldBytes.of(value);
            }
        }
        now.last = row;
        add(now.rows + now.values - before);
    }

    /**
     * Whether a sampled row of the stage held this very short value before, as the rows of a dictionary's few words
     * do.
     */
    private boolean metBefore(final Object value) {
        if (now.sampled == null) {
            now.sampled = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        }
        return now.sampled.size() < REMEMBERED ? !now.sampled.add(value) : now.sampled.contains(value);
    }

    /** Whether a row holds a value, looked for at a place first. */
    private static boolean holds(final Row row, final int place, final Object value) {
        if (row == null) {
            return false;
        }
        final int width = row.size();
        if (place < width && row.getValue(place) == value) {
            return true;
        }
        for (int i = 0; i < width; i++) {
            if (row.getValue(i) == value) {
                return true;
            }
        }
        return false;
    }

    /** The bytes of a large value the stage meets for the first time, or 0. */
    private long countOnce(final Object value) {
        if (now.counted == null) {
            now.counted = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        }
        return now.counted.add(value) ? HeldBytes.of(value) : 0;
    }

    /**
     * Charges a large value of a row still being built, which {@link #charge(Row, Row)} counts no second time: a row
     * of many large values is refused before it holds them all.
     *
     * @param value the value
     * @param from  the row it may be read from, or null
     */
    public static void chargeValue(final Object value, final Row from) {
        final QueryMemory budget = pinned();
        if (budget != null && HeldBytes.mayBeLarge(value) && !holds(from, 0, value)) {
            final long bytes = budget.countOnce(value);
            budget.now.values += bytes;
            budget.add(bytes);
        }
    }

    /**
     * Charges the large value an aggregate answers for a group, but where it is a value of one of the group's rows - a
     * MIN's, an ANY_VALUE's.
     *
     * @param value the value
     * @param rows  the group's rows
     */
    public static void chargeAggregate(final Object value, final List<Row> rows) {
        if (pinned() == null || !HeldBytes.mayBeLarge(value)) {
            return;
        }
        for (final Row row : rows) {
            if (holds(row, 0, value)) {
                sharedValue(value);
                return;
            }
        }
        chargeValue(value, null);
    }

    /**
     * Notes a row a stage hands on as it was given, whose values are counted where they were made.
     *
     * @param row the row
     * @return the row
     */
    static Row passedOn(final Row row) {
        final QueryMemory budget = pinned();
        if (budget != null) {
            budget.now.rows += HeldBytes.REFERENCE;
            budget.add(HeldBytes.REFERENCE);
        }
        return row;
    }

    /**
     * Notes a value of the stage's rows as one that belongs to what is held already, a member read out of a document:
     * its row is then charged for the reference to it.
     *
     * @param value the value
     */
    public static void sharedValue(final Object value) {
        final QueryMemory budget = pinned();
        if (budget != null && HeldBytes.mayBeLarge(value)) {
            if (budget.now.counted == null) {
                budget.now.counted = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
            }
            if (budget.now.counted.add(value) && value instanceof VariantValue) {
                budget.now.values += HeldBytes.ENTRY;
                budget.add(HeldBytes.ENTRY);
            }
        }
    }

    /**
     * Charges a value a stage gathers beside its rows until it has computed them: an aggregate's argument, a key.
     *
     * @param value the value
     * @param from  the row it may be read from, or null
     */
    public static void gather(final Object value, final Row from) {
        final QueryMemory budget = pinned();
        if (budget == null) {
            return;
        }
        final long count = budget.now.charges++;
        long bytes = 2 * HeldBytes.REFERENCE;
        if (HeldBytes.mayBeLarge(value)) {
            bytes += holds(from, 0, value) ? 0 : budget.countOnce(value);
        } else if (count < COUNTED_SINGLY || count % SAMPLE == 0) {
            bytes += holds(from, 0, value) ? 0 : (count < COUNTED_SINGLY ? 1 : SAMPLE) * HeldBytes.of(value);
        }
        budget.now.state += bytes;
        budget.add(bytes);
    }

    /**
     * Adds a key to a set a stage gathers, and charges it when it is a new one.
     *
     * @param seen  the keys met
     * @param key   the key: a value as it is compared, or a list of them, whose values are the rows' own
     * @param value the value the key was made of, counted already, or null
     * @return whether the key is new
     */
    public static <K> boolean addKey(final Set<K> seen, final K key, final Object value) {
        final boolean added = seen.add(key);
        if (added && everLimited) {
            gatherKey(key, value);
        }
        return added;
    }

    /**
     * Charges a key a stage gathers in a set or a map.
     *
     * @param key   the key: a value as it is compared, or a list of them, whose values are the rows' own
     * @param value the value the key was made of, counted already, or null
     */
    public static void gatherKey(final Object key, final Object value) {
        if (pinned() != null) {
            gatherBytes(HeldBytes.ENTRY + (key instanceof List ? HeldBytes.ofRow(((List<?>) key).size())
                : key == value ? 0 : HeldBytes.of(key)));
        }
    }

    /**
     * Charges what a stage gathers beside its rows.
     *
     * @param bytes the bytes it takes
     */
    public static void gatherBytes(final long bytes) {
        final QueryMemory budget = pinned();
        if (budget != null) {
            budget.now.state += bytes;
            budget.add(bytes);
        }
    }

    /**
     * Charges the lists a stage sorts its rows into.
     *
     * @param rows how many rows they hold together
     */
    public static void gatherRows(final int rows) {
        gatherBytes(2 * HeldBytes.REFERENCE * rows);
    }

    /**
     * Lets go of the rows of a relation one row was joined with, whose values the joined rows go on holding.
     *
     * @param mark what {@link #mark} answered before the relation was read, or null with no budget
     * @param rows the relation's rows
     */
    public static void joined(final MemoryMark mark, final List<Row> rows) {
        final QueryMemory budget = mark == null ? null : pinned();
        if (budget != null) {
            final long made = budget.now.withoutKept() - mark.withoutKept();
            budget.restore(mark, budget.now.kept);
            final long values = Math.max(0, made - rowsOf(rows));
            budget.now.values += values;
            budget.held += values;
        }
    }

    /**
     * Charges a text a function has put into the value it builds, until the function hands that on.
     *
     * @param part the text
     */
    public static void building(final String part) {
        final QueryMemory budget = pinned();
        if (budget != null) {
            final long bytes = HeldBytes.ENTRY + HeldBytes.ofText(part);
            budget.now.passing += bytes;
            budget.add(bytes);
        }
    }

    /**
     * Refuses a function that is about to cut a long text into more parts than the statement may hold.
     *
     * @param text      the text
     * @param delimiter what stands between two parts, not empty
     * @throws QueryMemoryExceededException when the parts would hold more than its budget
     */
    public static void requireRoomForParts(final String text, final String delimiter) {
        final QueryMemory budget = pinned();
        if (budget == null || text.length() < PARTS_COUNTED_FROM) {
            return;
        }
        long parts = 1;
        for (int at = text.indexOf(delimiter); at >= 0; at = text.indexOf(delimiter, at + delimiter.length())) {
            parts++;
        }
        budget.requireRoom(parts, text);
    }

    /**
     * {@link #requireRoomForParts} for a text any of whose delimiter characters ends a token.
     *
     * @param text       the text
     * @param delimiters the characters
     * @throws QueryMemoryExceededException when the tokens would hold more than its budget
     */
    public static void requireRoomForTokens(final String text, final String delimiters) {
        final QueryMemory budget = pinned();
        if (budget == null || text.length() < PARTS_COUNTED_FROM) {
            return;
        }
        long parts = 1;
        for (int i = 1; i < text.length(); i++) {
            if (delimiters.indexOf(text.charAt(i)) >= 0 && delimiters.indexOf(text.charAt(i - 1)) < 0) {
                parts++;
            }
        }
        budget.requireRoom(parts, text);
    }

    /**
     * Refuses a long text the statement is about to have parsed where what reading it takes is more than it may hold: a
     * block's expression is written out with the values of the variables it reads.
     *
     * @param text the text
     * @throws QueryMemoryExceededException when reading it would hold more than its budget
     */
    static void requireRoomToRead(final String text) {
        final QueryMemory budget = pinned();
        if (budget != null && text.length() >= PARTS_COUNTED_FROM) {
            budget.requireRoom(READING_BYTES * text.length());
        }
    }

    private void requireRoom(final long parts, final String text) {
        requireRoom(parts * PART_BYTES + text.length());
    }

    private void requireRoom(final long bytes) {
        add(bytes);
        held -= bytes;
    }

    /**
     * What the expression being computed has made so far, to hand to {@link #made}.
     *
     * @return the bytes, 0 with no budget
     */
    public static long passing() {
        final QueryMemory budget = pinned();
        return budget == null ? 0 : budget.now.passing;
    }

    /**
     * A value an operation of an expression has made: the values it was made of are let go, and it is held until the
     * operation around it has made its own.
     *
     * @param value  the value
     * @param before what {@link #passing} answered before the operation read its operands
     * @return the value
     */
    public static Object made(final Object value, final long before) {
        final QueryMemory budget = pinned();
        if (budget != null) {
            final long bytes = before + HeldBytes.ofPassing(value);
            final long change = bytes - budget.now.passing;
            budget.now.passing = bytes;
            if (change > 0) {
                budget.add(change);
            } else {
                budget.held += change;
            }
        }
        return value;
    }

    /**
     * Turns what was counted since a mark into a relation the running pipeline keeps until it ends.
     *
     * @param mark the mark, or null with no budget
     */
    public static void pin(final MemoryMark mark) {
        final QueryMemory budget = mark == null ? null : pinned();
        if (budget != null) {
            final long pinned = budget.now.withoutKept() - mark.withoutKept();
            budget.restore(mark, budget.now.kept);
            budget.now.pinned += pinned;
            budget.held += pinned;
        }
    }

    /**
     * Keeps what the expression being computed has read, for the rows to come: a subquery's answer that stands for
     * every row, until the pipeline computing the expression ends.
     */
    public static void keep() {
        final QueryMemory budget = pinned();
        if (budget != null) {
            budget.now.kept += budget.now.pinned - budget.now.relations;
            budget.now.pinned = budget.now.relations;
        }
    }

    /**
     * Charges the set or the map a subquery's answer is held in for the rows to come beside its rows.
     *
     * @param entries how many entries it has
     */
    public static void keepEntries(final int entries) {
        final QueryMemory budget = pinned();
        if (budget != null) {
            final long bytes = HeldBytes.ENTRY * entries;
            budget.now.kept += bytes;
            budget.add(bytes);
        }
    }

    /**
     * Ends a pipeline's stage. What it gathered is let go, the output of the stage before it is released, and its own
     * output is counted: its rows, and of the values the stages made those it can still hold. An output whose rows are
     * among those the stage was given - a filter's, an ordering's - keeps their part of what they were counted as. The
     * rows of a relation in hand belong to the relation.
     *
     * @param mark   what {@link #beginStage} answered before the stage ran
     * @param before what the stage before it was settled at, or null for the first
     * @param given  the rows the stage was given
     * @param output the stage's output
     * @param inHand whether the stage hands on a relation - a table's rows, or those of a query counted as it ran
     * @return what the output is counted as, to release when the next stage ends
     * @throws QueryMemoryExceededException when the statement holds more than its budget
     */
    public static MemoryMark settle(final MemoryMark mark, final MemoryMark before, final List<Row> given,
                                    final List<Row> output, final boolean inHand) {
        final QueryMemory budget = pinned();
        if (budget == null) {
            return null;
        }
        if (budget.exceeded) {
            throw budget.refusal();
        }
        final MemoryMark after = new MemoryMark();
        if (inHand) {
            pin(mark);
            after.rows = HeldBytes.REFERENCE * output.size();
        } else if (output == given) {
            if (before != null) {
                after.rows = before.rows;
                after.values = before.values;
            }
        } else if (passesOn(given, output)) {
            final double part = (double) output.size() / Math.max(1, given.size());
            after.rows = HeldBytes.REFERENCE * output.size();
            if (before != null) {
                after.rows += (long) (part * before.rows);
                after.values = Math.min(before.values,
                    before.values > WEIGHED_AGAIN ? valuesOf(output) : Long.MAX_VALUE);
            }
        } else {
            budget.settleMade(mark, before, output, after);
        }
        final long pinned = budget.now.pinned;
        budget.restore(mark, budget.now.kept);
        budget.now.pinned = pinned;
        budget.now.rows += after.rows - (before == null ? 0 : before.rows);
        budget.now.values += after.values - (before == null ? 0 : before.values);
        budget.held = budget.now.withoutKept() + budget.now.kept + budget.variables;
        budget.add(0);
        return after;
    }

    /** What an output of rows the stage made is counted as. */
    private void settleMade(final MemoryMark mark, final MemoryMark before, final List<Row> output,
                            final MemoryMark after) {
        after.rows = rowsOf(output);
        final boolean charged = now.rows != mark.rows || now.values != mark.values;
        if (!charged && now.pinned > mark.pinned) {
            // It answers the rows of a relation it had read, which is counted already.
            after.rows = HeldBytes.REFERENCE * output.size();
            return;
        }
        if (!charged) {
            // A stage that says nothing of its rows is taken to have made every value of them.
            after.values = valuesOf(output);
            return;
        }
        after.values = now.values - mark.values + (before == null ? 0 : before.values);
        if (after.values > WEIGHED_AGAIN) {
            after.values = Math.min(after.values, valuesOf(output));
        }
    }

    /** The bytes the values of a list's rows take, a value they share counted once. */
    private static long valuesOf(final List<Row> rows) {
        return smallOf(rows) + largeOf(rows);
    }

    /**
     * Ends a pipeline: its rows are the caller's now, and what its stages and the relations they read held is let go
     * but for them.
     *
     * @param start  what {@link #mark} answered before the first stage ran
     * @param output the pipeline's rows
     */
    public static void handOn(final MemoryMark start, final List<Row> output) {
        final QueryMemory budget = start == null ? null : pinned();
        if (budget != null) {
            final long built = budget.now.withoutKept() + budget.now.kept - start.withoutKept() - start.kept;
            final long bytes = built > WEIGHED_AGAIN || output.size() <= SAMPLE
                ? Math.min(built, estimate(output)) : built;
            budget.restore(start, start.kept);
            budget.now.pinned += bytes;
            budget.held += bytes;
        }
    }

    /**
     * Ends a statement of a block: whatever it built is let go but what the block's variables and cursors hold now.
     *
     * @param mark    what {@link #mark} answered before the statement ran, or null with no budget
     * @param scopes  the variables of every open scope, a value they share counted once
     * @param cursors the rows of the open cursors
     * @throws QueryMemoryExceededException when the variables hold more than the statement's budget
     */
    static void endBlockStatement(final MemoryMark mark, final Collection<Map<String, Object>> scopes,
                                  final List<ResultSet> cursors) {
        final QueryMemory budget = mark == null ? null : pinned();
        if (budget == null) {
            return;
        }
        final long read = budget.now.withoutKept() - mark.withoutKept();
        final Set<Object> met = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        final Map<List<Row>, Long> held = new IdentityHashMap<List<Row>, Long>();
        long bytes = 0;
        for (final Map<String, Object> scope : scopes) {
            for (final Object value : scope.values()) {
                if (value instanceof ResultSetVariable) {
                    bytes += budget.ofResult(((ResultSetVariable) value).getResultSet(), read, held);
                } else if (HeldBytes.mayBeLarge(value) && met.add(value)) {
                    bytes += HeldBytes.of(value);
                }
            }
        }
        for (final ResultSet cursor : cursors) {
            bytes += budget.ofResult(cursor, read, held);
        }
        budget.results = held;
        budget.variables = bytes;
        budget.restore(mark, mark.kept);
        budget.add(0);
    }

    /**
     * Lets go of what a block's failed statement built: a handler that takes the failure, the budget's own refusal
     * too, runs its statements with what is left.
     *
     * @param mark what {@link #mark} answered before the statement ran, or null with no budget
     */
    public static void failBlockStatement(final MemoryMark mark) {
        final QueryMemory budget = mark == null ? null : pinned();
        if (budget != null) {
            budget.restore(mark, mark.kept);
            budget.exceeded = false;
        }
    }

    /** What a result a variable holds counts as: its rows, and no more than was read when it was assigned. */
    private long ofResult(final ResultSet result, final long read, final Map<List<Row>, Long> held) {
        if (result == null || result.getRows() == null || held.containsKey(result.getRows())) {
            return 0;
        }
        final Long known = results.get(result.getRows());
        final long bytes = known != null ? known.longValue() : Math.min(read, estimate(result.getRows()));
        held.put(result.getRows(), Long.valueOf(bytes));
        return bytes;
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

    /** The bytes a list of rows holds, a value its rows share counted once. */
    static long estimate(final List<Row> rows) {
        return rowsOf(rows) + valuesOf(rows);
    }

    /** The bytes the rows of a list take without their values, from a sample of them. */
    private static long rowsOf(final List<Row> rows) {
        final int size = rows.size();
        final int step = Math.max(1, size / SAMPLE);
        long width = 0;
        int read = 0;
        for (int i = 0; i < size; i += step) {
            final Row row = rows.get(i);
            width += row == null ? 0 : row.size();
            read++;
        }
        return read == 0 ? 0 : size * HeldBytes.ofRow(0) + HeldBytes.REFERENCE * (width * size / read);
    }

    /** The bytes the short values of a list's rows take, from a sample of them: one met twice stands for itself. */
    private static long smallOf(final List<Row> rows) {
        final int size = rows.size();
        final int step = Math.max(1, size / SAMPLE);
        final Map<Object, Boolean> met = new IdentityHashMap<Object, Boolean>();
        int read = 0;
        for (int i = 0; i < size; i += step) {
            final Row row = rows.get(i);
            for (int c = 0; row != null && c < row.size(); c++) {
                final Object value = row.getValue(c);
                if (value != null && !HeldBytes.mayBeLarge(value)) {
                    met.put(value, Boolean.valueOf(met.containsKey(value)));
                }
            }
            read++;
        }
        long shared = 0;
        long single = 0;
        for (final Map.Entry<Object, Boolean> value : met.entrySet()) {
            if (value.getValue().booleanValue()) {
                shared += HeldBytes.of(value.getKey());
            } else {
                single += HeldBytes.of(value.getKey());
            }
        }
        return read == 0 ? 0 : shared + single * size / read;
    }

    /**
     * The bytes the large values of a list's rows take, each counted once. Of many documents a part is weighed, picked
     * without a step their order could keep to.
     */
    private static long largeOf(final List<Row> rows) {
        Set<Object> met = null;
        Row last = null;
        long bytes = 0;
        int documents = 0;
        for (int i = 0; i < rows.size(); i++) {
            final Row row = rows.get(i);
            for (int c = 0; row != null && c < row.size(); c++) {
                final Object value = row.getValue(c);
                if (HeldBytes.mayBeLarge(value) && !(last != null && c < last.size() && last.getValue(c) == value)) {
                    met = met == null ? Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()) : met;
                    if (!met.add(value)) {
                        continue;
                    }
                    if (!(value instanceof VariantValue) || ((VariantValue) value).heldNode() == null
                            || documents++ < DOCUMENTS_WEIGHED) {
                        bytes += HeldBytes.of(value);
                    } else if ((documents * 0x9E3779B9) >>> 28 == 0) {
                        bytes += DOCUMENTS_FOR_ONE * HeldBytes.of(value);
                    }
                }
            }
            last = row;
        }
        return bytes;
    }
}
