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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a refresh leaves when it is computed from the rows that go and the rows that come instead of from every row
 * the table's query answers: the same rows, statistics and micro-partitions {@link DynamicTableRefreshRecorder#diff}
 * computes from the whole answer, at the cost of the rows that changed and one pass over references.
 *
 * <p>The recorder matches each row read with the first held row of its content no row has taken, in order. Rows of
 * a content no row of which comes or goes match themselves. For a content that is touched the rows are matched as
 * the recorder matches them - the first of them in the new order with the first held, and so on - so where the
 * table holds several rows of one content, a row that goes may leave its partition to a later row of that content.
 * The held rows of a touched content are found by a hash kept for each row.
 */
final class DynamicTableDeltaMerge {

    private DynamicTableDeltaMerge() {
    }

    /**
     * {@link #merge(List, DynamicTableRefresh, List, int[], int[], int[], List, List)} from the rows the table holds
     * now.
     */
    static DynamicTableRefreshComputed merge(final DynamicTable dynamicTable, final int[] hashes,
                                             final int[] removed, final int[] addedAt,
                                             final List<List<Object>> addedValues, final List<String> addedIds) {
        final List<List<Object>> before = dynamicTable.getRefreshImage();
        return merge(before, dynamicTable.lastRefresh(), DynamicTableRefreshRecorder.heldPartitions(dynamicTable,
            before.size()), hashes, removed, addedAt, addedValues, addedIds);
    }

    /**
     * Computes the refresh.
     *
     * @param before       the rows the table holds, as its refreshes compare them
     * @param last         the table's last refresh, which holds the rows the change starts from
     * @param partitions   the micro-partition each row held lies in (see
     *                     {@link DynamicTableRefreshRecorder#heldPartitions})
     * @param hashes       the hash of each row held ({@link DynamicTableRefreshRecorder#plainHash} of the row as it
     *                     is compared)
     * @param removed      the places of the rows that go, rising
     * @param addedAt      the places the rows that come will stand at, rising
     * @param addedValues  the rows that come, each as its values, in the order of their places; the lists are
     *                     handed over, and nothing changes them after
     * @param addedIds     their identities, or null where the table's rows are not known by one
     * @return what the refresh will leave once it is published
     */
    static DynamicTableRefreshComputed merge(final List<List<Object>> before, final DynamicTableRefresh last,
                                             final List<Long> partitions, final int[] hashes,
                                             final int[] removed, final int[] addedAt,
                                             final List<List<Object>> addedValues, final List<String> addedIds) {
        final int held = before.size();
        final int coming = addedAt.length;
        final List<List<Object>> addedImage = new ArrayList<>(coming);
        final boolean[] comparedAsItIs = new boolean[coming];
        final int[] addedHash = new int[coming];
        final Map<RefreshRowKey, DeltaRowClass> classes = new HashMap<>();
        final RefreshHashSet touchedHashes = new RefreshHashSet(removed.length + coming);
        for (final int place : removed) {
            final RefreshRowKey key = new RefreshRowKey(before.get(place), hashes[place]);
            if (!classes.containsKey(key)) {
                classes.put(key, new DeltaRowClass());
            }
            touchedHashes.add(hashes[place]);
        }
        for (int a = 0; a < coming; a++) {
            // A row that is compared by its own values is held once: the list it is compared by stands for the
            // row too.
            final List<Object> row = DynamicTableRefreshRecorder.normalized(addedValues.get(a));
            comparedAsItIs[a] = DynamicTableRefreshRecorder.comparedAsItIs(row, addedValues.get(a));
            addedImage.add(row);
            addedHash[a] = DynamicTableRefreshRecorder.plainHash(row);
            final RefreshRowKey key = new RefreshRowKey(row, addedHash[a]);
            DeltaRowClass rows = classes.get(key);
            if (rows == null) {
                rows = new DeltaRowClass();
                classes.put(key, rows);
            }
            rows.come(a);
            touchedHashes.add(addedHash[a]);
        }
        if (!classes.isEmpty()) {
            // Every held row of a touched content, in order: the ones that go among them.
            for (int place = 0; place < held; place++) {
                if (touchedHashes.contains(hashes[place])) {
                    final DeltaRowClass rows = classes.get(new RefreshRowKey(before.get(place), hashes[place]));
                    if (rows != null) {
                        rows.hold(place);
                    }
                }
            }
        }
        // How many rows that come stand before the survivor of each rank: a row that comes at place p as the x-th
        // of them has p - x survivors before it.
        final int[] survivorsBefore = new int[coming];
        for (int a = 0; a < coming; a++) {
            survivorsBefore[a] = addedAt[a] - a;
        }
        final int[] addedMatch = new int[coming];
        Arrays.fill(addedMatch, -1);
        long[] moved = new long[8];
        int movedCount = 0;
        final Set<Long> touched = new LinkedHashSet<>();
        long inserted = 0;
        long deleted = 0;
        for (final DeltaRowClass rows : classes.values()) {
            final int heldCount = rows.heldCount();
            int h = 0;
            int a = 0;
            int rank = 0;
            while (true) {
                while (h < heldCount && Arrays.binarySearch(removed, rows.heldAt(h)) >= 0) {
                    h++;
                }
                final int survivorPlace = h < heldCount
                    ? newPlace(rows.heldAt(h), removed, survivorsBefore) : Integer.MAX_VALUE;
                final int comingPlace = a < rows.comingCount() ? addedAt[rows.comingAt(a)] : Integer.MAX_VALUE;
                if (survivorPlace == Integer.MAX_VALUE && comingPlace == Integer.MAX_VALUE) {
                    break;
                }
                final int source = rank < heldCount ? rows.heldAt(rank) : -1;
                if (source < 0) {
                    inserted++;
                }
                if (survivorPlace < comingPlace) {
                    final int place = rows.heldAt(h++);
                    if (source != place) {
                        if (movedCount == moved.length) {
                            moved = Arrays.copyOf(moved, movedCount * 2);
                        }
                        moved[movedCount++] = ((long) place << 32) | (source & 0xffffffffL);
                    }
                } else {
                    addedMatch[rows.comingAt(a++)] = source;
                }
                rank++;
            }
            for (int gone = rank; gone < heldCount; gone++) {
                deleted++;
                touched.add(partitions.get(rows.heldAt(gone)));
            }
        }
        Arrays.sort(moved, 0, movedCount);
        final boolean changes = inserted != 0 || deleted != 0;
        final boolean known = last.hasRowIds();
        final int count = held - removed.length + coming;
        final List<List<Object>> values = new ArrayList<>(count);
        final List<String> ids = known ? new ArrayList<String>(count) : null;
        final List<List<Object>> image = new ArrayList<>(count);
        final List<Long> laid = new ArrayList<>(count);
        final int[] newHashes = new int[count];
        long copied = 0;
        int r = 0;
        int a = 0;
        int m = 0;
        int at = 0;
        // The partition asked about last and whether the refresh leaves it: rows of one partition stand together.
        Long lastAsked = null;
        boolean lastStays = false;
        for (int place = 0; place <= held; place++) {
            while (a < coming && addedAt[a] == at) {
                final int source = addedMatch[a];
                final List<Object> read = comparedAsItIs[a] ? addedImage.get(a) : addedValues.get(a);
                // A row that comes is the caller's own list, handed over: it is kept as it is.
                values.add(source >= 0 && DynamicTableRefreshRecorder.sameValues(last.rowAt(source), read)
                    ? last.rowAt(source) : read);
                if (known) {
                    ids.add(addedIds.get(a));
                }
                image.add(source >= 0 ? before.get(source) : addedImage.get(a));
                newHashes[at] = addedHash[a];
                if (!changes) {
                    laid.add(partitions.get(source));
                } else if (source >= 0 && !touched.contains(partitions.get(source))) {
                    laid.add(partitions.get(source));
                } else {
                    copied += source >= 0 ? 1 : 0;
                    laid.add(DynamicTableRefreshComputed.FRESH);
                }
                a++;
                at++;
            }
            if (place == held) {
                break;
            }
            if (r < removed.length && removed[r] == place) {
                r++;
                continue;
            }
            int source = place;
            if (m < movedCount && (int) (moved[m] >>> 32) == place) {
                source = (int) moved[m++];
            }
            values.add(last.rowAt(place));
            if (known) {
                ids.add(last.rowIdAt(place));
            }
            image.add(before.get(place));
            newHashes[at] = hashes[place];
            final Long was = source < 0 ? null : partitions.get(source);
            if (!changes) {
                laid.add(was);
            } else {
                if (was != null && was != lastAsked) {
                    lastAsked = was;
                    lastStays = !touched.contains(was);
                }
                if (was != null && lastStays) {
                    laid.add(was);
                } else {
                    copied += was == null ? 0 : 1;
                    laid.add(DynamicTableRefreshComputed.FRESH);
                }
            }
            at++;
        }
        if (a != coming || at != count) {
            throw new IllegalStateException("The rows that come do not stand at rising places of the table's rows");
        }
        final DynamicTableRefreshComputed computed = new DynamicTableRefreshComputed(last, values, ids, image, laid,
            changes ? new long[] {inserted, copied, deleted, inserted + copied > 0 ? 1 : 0, touched.size()} : null,
            removed, addedAt);
        computed.hashes = newHashes;
        computed.heldPartitions = partitions;
        return computed;
    }

    /** Where a row that stays will stand: after the rows that stay before it and the rows that come before it. */
    private static int newPlace(final int place, final int[] removed, final int[] survivorsBefore) {
        // The row's rank among the rows that stay.
        final int gone = -(Arrays.binarySearch(removed, place) + 1);
        final int rank = place - gone;
        int low = 0;
        int high = survivorsBefore.length;
        while (low < high) {
            final int mid = (low + high) >>> 1;
            if (survivorsBefore[mid] <= rank) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return rank + low;
    }
}
