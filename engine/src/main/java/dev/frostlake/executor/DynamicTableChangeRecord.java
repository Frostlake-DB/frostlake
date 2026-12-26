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

import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.metastore.model.PartitionRuns;
import dev.frostlake.persistence.SavedObjectStream;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a refresh of a dynamic table changed in the rows of the refresh before it, as the write-ahead log keeps it: for
 * each row the table will hold either the place of the row of the refresh before that it is, or the row itself. Beside
 * it the micro-partition each row lies in and each row's identity, both told as what differs from the refresh before.
 * So a refresh costs the log the rows that came, whatever the table holds, and reading it back gives what the refresh
 * computed without running the table's query.
 *
 * <p>A partition is told by its place among the partitions of the refresh before, in the order its rows show them: the
 * numbers themselves are drawn by the engine that holds the table, and drawn again by a replay.
 */
final class DynamicTableChangeRecord {

    /** The rows the row stream writes at once: it forgets what a batch named before the next. */
    private static final int BATCH = 1024;
    private static final int BUFFER = 1 << 16;
    /** Stands for the partition the refresh adds. */
    private static final int ADDED = -1;

    private DynamicTableChangeRecord() {
    }

    /**
     * Writes a computed refresh that is not published yet.
     *
     * @param computed what the refresh computed
     * @param stream   where it goes; it is flushed and not closed
     * @throws IOException when it cannot be written
     */
    static void write(final DynamicTableRefreshComputed computed, final OutputStream stream) throws IOException {
        final DataOutputStream out = new DataOutputStream(new BufferedOutputStream(stream, BUFFER));
        final List<Long> partitionsBefore = computed.heldPartitions;
        final DynamicTableRefresh before = computed.before != null
            && computed.before.size() == partitionsBefore.size() ? computed.before : null;
        final int held = before == null ? 0 : before.size();
        final int count = computed.values.size();
        out.writeInt(partitionsBefore.size());
        out.writeInt(count);
        out.writeBoolean(computed.changed != null);
        if (computed.changed != null) {
            for (final long number : computed.changed) {
                out.writeLong(number);
            }
        }
        final boolean byChange = computed.removedAt != null;
        out.writeBoolean(byChange);
        // The places of the rows the refresh before does not hold.
        final int[] written;
        if (byChange) {
            written = computed.addedAt;
            writeRuns(out, held, computed.removedAt, written);
            writePartitions(out, PartitionRuns.of(partitionsBefore), PartitionRuns.of(computed.laid),
                computed.removedAt, written);
            writeIdentities(out, computed.ids, written);
        } else {
            final int[] from = matched(computed, before);
            writeRuns(out, from);
            writePartitions(out, partitionsBefore, computed.laid, from);
            writeIdentities(out, computed.ids, before, from);
            written = unmatched(from);
        }
        out.flush();
        final ObjectOutputStream rows = new ObjectOutputStream(out);
        final ArrayList<ArrayList<Object>> batch = new ArrayList<ArrayList<Object>>();
        for (final int r : written) {
            batch.add(new ArrayList<Object>(computed.values.get(r)));
            if (batch.size() == BATCH) {
                writeBatch(rows, batch);
            }
        }
        if (!batch.isEmpty()) {
            writeBatch(rows, batch);
        }
        rows.flush();
    }

    /** How many rows a computed refresh gives a record to hold: those the refresh before does not. */
    static int rowsWritten(final DynamicTableRefreshComputed computed) {
        if (computed.addedAt != null) {
            return computed.addedAt.length;
        }
        int written = 0;
        for (final int at : matched(computed, computed.before != null
                && computed.before.size() == computed.heldPartitions.size() ? computed.before : null)) {
            written += at < 0 ? 1 : 0;
        }
        return written;
    }

    private static void writeBatch(final ObjectOutputStream rows, final ArrayList<ArrayList<Object>> batch)
            throws IOException {
        rows.writeUnshared(new ArrayList<ArrayList<Object>>(batch));
        // What the batch named is not named again: without this the stream remembers every value written.
        rows.reset();
        batch.clear();
    }

    /** {@link #writeRuns(DataOutputStream, int[])} of a refresh by change, from what it changed. */
    private static void writeRuns(final DataOutputStream out, final int held, final int[] removed, final int[] added)
            throws IOException {
        final KeptRuns kept = new KeptRuns(held, removed, added);
        int at = 0;
        while (kept.next()) {
            if (kept.to() > at) {
                out.writeInt(-1);
                out.writeInt(kept.to() - at);
            }
            out.writeInt(kept.from());
            out.writeInt(kept.length());
            at = kept.to() + kept.length();
        }
        final int count = held - removed.length + added.length;
        if (count > at) {
            out.writeInt(-1);
            out.writeInt(count - at);
        }
    }

    /**
     * {@link #writePartitions(DataOutputStream, List, List, int[])} of a refresh by change: what is told of the rows
     * that stay is told run by run.
     */
    private static void writePartitions(final DataOutputStream out, final PartitionRuns before,
                                        final PartitionRuns laid, final int[] removed, final int[] added)
            throws IOException {
        final Map<Long, Integer> places = new LinkedHashMap<Long, Integer>();
        for (int run = 0; run < before.runs(); run++) {
            if (!places.containsKey(before.partition(run))) {
                places.put(before.partition(run), Integer.valueOf(places.size()));
            }
        }
        final boolean[] anew = new boolean[places.size()];
        final boolean[] seen = new boolean[places.size()];
        final KeptRuns first = new KeptRuns(before.size(), removed, added);
        while (first.next()) {
            for (int at = first.from(); at < first.from() + first.length();) {
                final int run = before.runAt(at);
                final int place = places.get(before.partition(run)).intValue();
                if (!seen[place]) {
                    seen[place] = true;
                    anew[place] = laid.get(first.to() + at - first.from()).equals(DynamicTableRefreshComputed.FRESH);
                }
                at = before.end(run);
            }
        }
        out.writeInt(places.size());
        for (final boolean written : anew) {
            out.writeBoolean(written);
        }
        int[] elsewhere = new int[16];
        int told = 0;
        final KeptRuns kept = new KeptRuns(before.size(), removed, added);
        boolean more = kept.next();
        int a = 0;
        int at = 0;
        while (more || a < added.length) {
            final boolean came = a < added.length && added[a] == at;
            final int lies = laid.runAt(at);
            final int place = laid.partition(lies).equals(DynamicTableRefreshComputed.FRESH) ? ADDED
                : places.get(laid.partition(lies)).intValue();
            int to = at + 1;
            int supposed = ADDED;
            if (came) {
                a++;
            } else {
                final int old = kept.from() + at - kept.to();
                final int lay = before.runAt(old);
                final int was = places.get(before.partition(lay)).intValue();
                supposed = anew[was] ? ADDED : was;
                to = Math.min(kept.to() + kept.length(), Math.min(laid.end(lies), at + before.end(lay) - old));
            }
            for (int r = at; place != supposed && r < to; r++) {
                if (told + 2 > elsewhere.length) {
                    elsewhere = Arrays.copyOf(elsewhere, elsewhere.length * 2);
                }
                elsewhere[told++] = r;
                elsewhere[told++] = place;
            }
            at = to;
            if (more && at == kept.to() + kept.length()) {
                more = kept.next();
            }
        }
        out.writeInt(told / 2);
        for (int i = 0; i < told; i++) {
            out.writeInt(elsewhere[i]);
        }
    }

    /** {@link #writeIdentities} of a refresh by change: a row that stays keeps its identity. */
    private static void writeIdentities(final DataOutputStream out, final List<String> ids, final int[] added)
            throws IOException {
        out.writeBoolean(ids != null);
        if (ids == null) {
            return;
        }
        for (final int r : added) {
            out.writeUTF(ids.get(r));
        }
        out.writeInt(0);
    }

    /** The places of the rows that are kept as none of the refresh before. */
    private static int[] unmatched(final int[] from) {
        final int[] places = new int[from.length];
        int count = 0;
        for (int r = 0; r < from.length; r++) {
            if (from[r] < 0) {
                places[count++] = r;
            }
        }
        return Arrays.copyOf(places, count);
    }

    /** For a refresh by the whole query, the place of the row of the refresh before that each row is kept as. */
    private static int[] matched(final DynamicTableRefreshComputed computed, final DynamicTableRefresh before) {
        final int count = computed.values.size();
        final int[] from = new int[count];
        for (int r = 0; r < count; r++) {
            final int at = computed.matched == null || before == null ? -1 : computed.matched[r];
            from[r] = at >= 0 && computed.values.get(r) == before.rowAt(at) ? at : -1;
        }
        return from;
    }

    private static void writeRuns(final DataOutputStream out, final int[] from) throws IOException {
        int at = 0;
        while (at < from.length) {
            int to = at + 1;
            while (to < from.length && (from[at] < 0 ? from[to] < 0 : from[to] == from[at] + to - at)) {
                to++;
            }
            out.writeInt(from[at]);
            out.writeInt(to - at);
            at = to;
        }
    }

    private static int[] readRuns(final DataInputStream in, final int count) throws IOException {
        final int[] from = new int[count];
        int at = 0;
        while (at < count) {
            final int start = in.readInt();
            final int length = in.readInt();
            if (length <= 0 || length > count - at) {
                throw new IOException("a refresh's rows are not told whole");
            }
            for (int i = 0; i < length; i++) {
                from[at + i] = start < 0 ? -1 : start + i;
            }
            at += length;
        }
        return from;
    }

    /** Each distinct partition of the rows held with its place among them, in the order the rows show them. */
    private static Map<Long, Integer> places(final List<Long> partitions) {
        final Map<Long, Integer> places = new LinkedHashMap<Long, Integer>();
        Long last = null;
        for (final Long partition : partitions) {
            if (partition != last) {
                last = partition;
                if (!places.containsKey(partition)) {
                    places.put(partition, Integer.valueOf(places.size()));
                }
            }
        }
        return places;
    }

    /**
     * The partitions the refresh leaves standing and those it writes anew, then each row that lies elsewhere than that
     * says: a row that came lies in the partition added, one that stayed where it lay, or in the partition added where
     * its own is written anew.
     */
    private static void writePartitions(final DataOutputStream out, final List<Long> before, final List<Long> laid,
                                        final int[] from) throws IOException {
        final Map<Long, Integer> places = places(before);
        final int[] placeOf = placeOf(before, places);
        final boolean[] anew = new boolean[places.size()];
        final boolean[] seen = new boolean[places.size()];
        for (int r = 0; r < from.length; r++) {
            if (from[r] >= 0 && !seen[placeOf[from[r]]]) {
                seen[placeOf[from[r]]] = true;
                anew[placeOf[from[r]]] = laid.get(r).equals(DynamicTableRefreshComputed.FRESH);
            }
        }
        out.writeInt(places.size());
        for (final boolean written : anew) {
            out.writeBoolean(written);
        }
        int[] elsewhere = new int[16];
        int told = 0;
        Long last = null;
        int lastPlace = ADDED;
        for (int r = 0; r < from.length; r++) {
            final Long partition = laid.get(r);
            if (partition != last) {
                last = partition;
                lastPlace = partition.equals(DynamicTableRefreshComputed.FRESH) ? ADDED
                    : places.get(partition).intValue();
            }
            if (lastPlace != supposed(from[r], placeOf, anew)) {
                if (told + 2 > elsewhere.length) {
                    elsewhere = Arrays.copyOf(elsewhere, elsewhere.length * 2);
                }
                elsewhere[told++] = r;
                elsewhere[told++] = lastPlace;
            }
        }
        out.writeInt(told / 2);
        for (int i = 0; i < told; i++) {
            out.writeInt(elsewhere[i]);
        }
    }

    private static int[] placeOf(final List<Long> partitions, final Map<Long, Integer> places) {
        final int[] placeOf = new int[partitions.size()];
        Long last = null;
        int lastPlace = 0;
        for (int i = 0; i < placeOf.length; i++) {
            final Long partition = partitions.get(i);
            if (partition != last) {
                last = partition;
                lastPlace = places.get(partition).intValue();
            }
            placeOf[i] = lastPlace;
        }
        return placeOf;
    }

    private static int supposed(final int from, final int[] placeOf, final boolean[] anew) {
        return from < 0 || anew[placeOf[from]] ? ADDED : placeOf[from];
    }

    private static List<Long> readPartitions(final DataInputStream in, final List<Long> before, final int[] from)
            throws IOException {
        final Map<Long, Integer> places = places(before);
        final List<Long> byPlace = new ArrayList<Long>(places.keySet());
        final boolean[] anew = new boolean[in.readInt()];
        for (int i = 0; i < anew.length; i++) {
            anew[i] = in.readBoolean();
        }
        if (anew.length != byPlace.size()) {
            throw new IOException("the table's micro-partitions are not those the refresh started from");
        }
        final int[] placeOf = placeOf(before, places);
        final List<Long> laid = new ArrayList<Long>(from.length);
        for (int r = 0; r < from.length; r++) {
            final int place = supposed(from[r], placeOf, anew);
            laid.add(place == ADDED ? DynamicTableRefreshComputed.FRESH : byPlace.get(place));
        }
        final int elsewhere = in.readInt();
        for (int i = 0; i < elsewhere; i++) {
            final int r = in.readInt();
            final int place = in.readInt();
            laid.set(r, place == ADDED ? DynamicTableRefreshComputed.FRESH : byPlace.get(place));
        }
        return laid;
    }

    /** Whether the rows are known by identities, then each row's that came, and each stayed row's that is another. */
    private static void writeIdentities(final DataOutputStream out, final List<String> ids,
                                        final DynamicTableRefresh before, final int[] from) throws IOException {
        out.writeBoolean(ids != null);
        if (ids == null) {
            return;
        }
        int others = 0;
        for (int r = 0; r < from.length; r++) {
            if (from[r] < 0) {
                out.writeUTF(ids.get(r));
            } else if (!ids.get(r).equals(before.rowIdAt(from[r]))) {
                others++;
            }
        }
        out.writeInt(others);
        for (int r = 0; others > 0 && r < from.length; r++) {
            if (from[r] >= 0 && !ids.get(r).equals(before.rowIdAt(from[r]))) {
                out.writeInt(r);
                out.writeUTF(ids.get(r));
            }
        }
    }

    /**
     * The identities as the refresh gave them, or null where the rows are not known by any - or cannot be: a row that
     * stayed has the identity it had, which the table no longer knows.
     */
    private static List<String> readIdentities(final DataInputStream in, final DynamicTableRefresh before,
                                               final int[] from) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        final List<String> ids = new ArrayList<String>(from.length);
        for (int r = 0; r < from.length; r++) {
            ids.add(from[r] < 0 ? in.readUTF() : before.rowIdAt(from[r]));
        }
        final int others = in.readInt();
        for (int i = 0; i < others; i++) {
            final int r = in.readInt();
            ids.set(r, in.readUTF());
        }
        for (final String id : ids) {
            if (id == null) {
                return null;
            }
        }
        return ids;
    }

    /**
     * Reads back what {@link #write} wrote, over the table as the refresh before left it.
     *
     * @param dynamicTable the table
     * @param stream       what was written; it is not closed
     * @param identified   whether the identities the refresh gave the rows still name the rows they named
     * @return what the refresh computed, for the recorder to publish
     * @throws IOException when it cannot be read, or the table does not hold the rows the refresh started from
     */
    static DynamicTableRefreshComputed read(final DynamicTable dynamicTable, final InputStream stream,
                                            final boolean identified) throws IOException {
        final DataInputStream in = new DataInputStream(stream);
        final DynamicTableRefresh last = dynamicTable.lastRefresh();
        final List<List<Object>> image = dynamicTable.getRefreshImage();
        final int held = image == null ? 0 : image.size();
        final int heldThen = in.readInt();
        if (heldThen != held) {
            throw new IOException("the table holds " + held + " rows where the refresh started from " + heldThen);
        }
        final DynamicTableRefresh before = last != null && last.size() == held ? last : null;
        final int count = in.readInt();
        long[] changed = null;
        if (in.readBoolean()) {
            changed = new long[5];
            for (int i = 0; i < changed.length; i++) {
                changed[i] = in.readLong();
            }
        }
        final boolean byChange = in.readBoolean();
        final int[] from = readRuns(in, count);
        final int[] stands = new int[held];
        Arrays.fill(stands, -1);
        int came = 0;
        for (int r = 0; r < count; r++) {
            if (from[r] < 0) {
                came++;
            } else if (before == null || from[r] >= held) {
                throw new IOException("the refresh keeps a row the table does not hold");
            } else {
                stands[from[r]] = r;
            }
        }
        final List<Long> laid = readPartitions(in, DynamicTableRefreshRecorder.heldPartitions(dynamicTable, held),
            from);
        final List<String> ids = readIdentities(in, before, from);
        final ObjectInputStream rows = new SavedObjectStream(in);
        final List<List<Object>> values = new ArrayList<List<Object>>(count);
        final List<List<Object>> compared = new ArrayList<List<Object>>(count);
        final int[] added = new int[came];
        int a = 0;
        List<?> batch = null;
        int next = 0;
        for (int r = 0; r < count; r++) {
            if (from[r] >= 0) {
                values.add(before.rowAt(from[r]));
                compared.add(image.get(from[r]));
                continue;
            }
            if (batch == null || next == batch.size()) {
                batch = batch(rows);
                next = 0;
            }
            final List<Object> row = row(batch.get(next++));
            final List<Object> normalized = DynamicTableRefreshRecorder.normalized(row);
            final boolean one = DynamicTableRefreshRecorder.comparedAsItIs(normalized, row);
            values.add(one ? normalized : row);
            compared.add(normalized);
            added[a++] = r;
        }
        int[] removed = null;
        if (byChange) {
            int gone = 0;
            removed = new int[held];
            for (int i = 0; i < held; i++) {
                if (stands[i] < 0) {
                    removed[gone++] = i;
                }
            }
            removed = Arrays.copyOf(removed, gone);
        }
        return new DynamicTableRefreshComputed(before, values, identified ? ids : null, compared, laid, changed,
            removed, byChange ? added : null);
    }

    private static List<?> batch(final ObjectInputStream rows) throws IOException {
        try {
            return (List<?>) rows.readUnshared();
        } catch (final ClassNotFoundException | ClassCastException unknown) {
            throw new IOException("a refresh's rows do not read back: " + unknown.getMessage(), unknown);
        }
    }

    private static List<Object> row(final Object read) throws IOException {
        if (!(read instanceof List)) {
            throw new IOException("a refresh's row does not read back");
        }
        return new ArrayList<Object>((List<?>) read);
    }
}
