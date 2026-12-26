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

package dev.frostlake.task;

import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.Schema;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which of a sweep's due dynamic tables are refreshed in one hold of the engine. A scheduled refresh of a table
 * refreshes the dynamic tables it reads first, in the same statement. So two due tables that reach a common table -
 * one reads the other, or both read a third - are refreshed in one hold, in the order the sweep found them: nothing
 * a session writes comes between them, and the table they share is read once and found unchanged after that, as it
 * is where the whole sweep is one hold. Due tables that reach no common table are refreshed in holds of their own,
 * and the statements that waited for the engine run in between.
 *
 * <p>What a table's refresh reaches is what its last scheduled refresh was seen to refresh with it; before the
 * first, what the refresh that made its rows kept of the tables it reads. A table nothing is known of yet has a
 * hold of its own, and a table it shares with another one may then be refreshed in both holds, each time over what
 * it holds by then - until its first scheduled refresh has been seen.
 */
final class SweepHolds {

    /**
     * The dynamic tables each table's last scheduled refresh refreshed with it, by the very table. The map and its
     * sets are replaced whole and never changed, so they are read without a lock. What a refresh learned is noted
     * holding the engine alone, one refresh after the other; a caller that refreshes due tables beside a sweep
     * without the engine's lock may drop what one of the two learned, which the next sweep learns again.
     */
    private volatile Map<DynamicTable, Set<DynamicTable>> refreshedWith =
        new IdentityHashMap<DynamicTable, Set<DynamicTable>>();

    /**
     * Notes what a table's scheduled refresh refreshed with it.
     *
     * @param table    the table
     * @param with     the other dynamic tables that refreshed while its refresh ran
     * @param complete whether the refresh ran to its end; one that failed may not have reached every table it reads,
     *                 and adds to what is known
     */
    void learned(final DynamicTable table, final Set<DynamicTable> with, final boolean complete) {
        final Map<DynamicTable, Set<DynamicTable>> known = refreshedWith;
        final Set<DynamicTable> before = known.get(table);
        if (!complete && before == null && with.isEmpty()) {
            return;
        }
        final Set<DynamicTable> now = Collections.newSetFromMap(new IdentityHashMap<DynamicTable, Boolean>());
        if (!complete && before != null) {
            now.addAll(before);
        }
        now.addAll(with);
        final Map<DynamicTable, Set<DynamicTable>> next = new IdentityHashMap<DynamicTable, Set<DynamicTable>>(known);
        next.put(table, now);
        refreshedWith = next;
    }

    /**
     * Forgets the tables the catalog no longer holds.
     *
     * @param held every dynamic table the catalog holds
     */
    void keepOnly(final Collection<DynamicTable> held) {
        final Map<DynamicTable, Set<DynamicTable>> known = refreshedWith;
        if (known.isEmpty()) {
            return;
        }
        final Map<DynamicTable, Set<DynamicTable>> kept = new IdentityHashMap<DynamicTable, Set<DynamicTable>>();
        for (final DynamicTable table : held) {
            final Set<DynamicTable> with = known.get(table);
            if (with != null) {
                kept.put(table, with);
            }
        }
        if (kept.size() != known.size()) {
            refreshedWith = kept;
        }
    }

    /**
     * Parts a sweep's due tables into holds.
     *
     * @param due the due tables, in the order the sweep found them
     * @return the holds, each with its tables in that order, a hold before another by its first table
     */
    List<List<DueDynamicTable>> of(final List<DueDynamicTable> due) {
        final Map<DynamicTable, Set<DynamicTable>> known = refreshedWith;
        final int[] holdOf = new int[due.size()];
        final Map<DynamicTable, Integer> firstReaching = new IdentityHashMap<DynamicTable, Integer>();
        for (int i = 0; i < due.size(); i++) {
            holdOf[i] = i;
            for (final DynamicTable reached : reached(known, due.get(i).getTable())) {
                final Integer earlier = firstReaching.get(reached);
                if (earlier == null) {
                    firstReaching.put(reached, Integer.valueOf(i));
                } else {
                    join(holdOf, earlier.intValue(), i);
                }
            }
        }
        final Map<Integer, List<DueDynamicTable>> holds = new LinkedHashMap<Integer, List<DueDynamicTable>>();
        for (int i = 0; i < due.size(); i++) {
            final Integer hold = Integer.valueOf(first(holdOf, i));
            List<DueDynamicTable> together = holds.get(hold);
            if (together == null) {
                together = new ArrayList<DueDynamicTable>();
                holds.put(hold, together);
            }
            together.add(due.get(i));
        }
        return new ArrayList<List<DueDynamicTable>>(holds.values());
    }

    /** The first table of the hold a table is in. */
    private static int first(final int[] holdOf, final int table) {
        int first = table;
        while (holdOf[first] != first) {
            first = holdOf[first];
        }
        return first;
    }

    /** Makes one hold of the holds two tables are in, under the earlier of their first tables. */
    private static void join(final int[] holdOf, final int one, final int other) {
        final int a = first(holdOf, one);
        final int b = first(holdOf, other);
        if (a != b) {
            holdOf[Math.max(a, b)] = Math.min(a, b);
        }
    }

    /** A table and the dynamic tables its scheduled refresh refreshes with it, as far as that is known. */
    private static Set<DynamicTable> reached(final Map<DynamicTable, Set<DynamicTable>> known,
                                             final DynamicTable table) {
        final Set<DynamicTable> reached = Collections.newSetFromMap(new IdentityHashMap<DynamicTable, Boolean>());
        final Deque<DynamicTable> open = new ArrayDeque<DynamicTable>();
        reached.add(table);
        open.push(table);
        while (!open.isEmpty()) {
            final DynamicTable next = open.pop();
            final Set<DynamicTable> seen = known.get(next);
            if (seen != null) {
                // Everything its refresh refreshed, the tables those read included.
                reached.addAll(seen);
                continue;
            }
            final Map<DynamicTable, Schema> read = next.getUpstreamRead();
            if (read != null) {
                for (final DynamicTable upstream : read.keySet()) {
                    if (reached.add(upstream)) {
                        open.push(upstream);
                    }
                }
            }
        }
        return reached;
    }
}
