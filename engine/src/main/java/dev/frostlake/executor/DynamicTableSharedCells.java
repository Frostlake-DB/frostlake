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
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.storage.SharedCells;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Passes the rows a refresh is about to put in place through the dynamic table's shared cell values (see
 * {@link SharedCells}), as a table's storage passes the rows written to it: a row the refresh made takes, for each
 * plain cell, the object of an equal value the table's column holds already. The rows the refresh kept from the
 * one before it are the objects they were.
 */
final class DynamicTableSharedCells {

    private DynamicTableSharedCells() {
    }

    /**
     * Puts a computed refresh in place (see {@link DynamicTableRefreshRecorder#publish}), its new rows stored
     * through the table's shared cell values where the engine shares them.
     *
     * @param config       the engine's configuration, or null for an engine with none
     * @param dynamicTable the dynamic table
     * @param computed     what the refresh computed
     * @return the rows inserted, copied and deleted, then the partitions added and removed; null when nothing changed
     */
    static long[] publish(final EngineConfig config, final DynamicTable dynamicTable,
                          final DynamicTableRefreshComputed computed) {
        return publish(config, dynamicTable, computed, DynamicTableRefreshRecorder.now());
    }

    /** {@link #publish(EngineConfig, DynamicTable, DynamicTableRefreshComputed)} for a refresh of a given moment. */
    static long[] publish(final EngineConfig config, final DynamicTable dynamicTable,
                          final DynamicTableRefreshComputed computed, final long millis) {
        if (config != null && config.isStorageSharedCells()) {
            share(dynamicTable, computed);
        }
        return DynamicTableRefreshRecorder.publish(dynamicTable, computed, millis);
    }

    /**
     * Shares the cells of the rows a computed refresh adds, in what it computed: nothing holds those rows yet.
     *
     * @param dynamicTable the dynamic table
     * @param computed     what the refresh computed and has not put in place
     */
    static void share(final DynamicTable dynamicTable, final DynamicTableRefreshComputed computed) {
        final SharedCells cells = dynamicTable.sharedCells();
        final List<List<Object>> values = computed.values;
        final List<List<Object>> image = computed.image;
        final boolean isAligned = image != null && image.size() == values.size();
        final int[] added = computed.addedAt;
        // A row the refresh before it held, and a row compared then, is the object it was and stays so: any of
        // them for a refresh that read its query whole, and for a refresh by change one of those that went, which
        // may stand again where a row of the same values came.
        final List<List<Object>> before = computed.before == null ? null : computed.before.heldRows();
        final List<List<Object>> comparedBefore = dynamicTable.getRefreshImage();
        final Map<List<Object>, Boolean> held = heldBefore(before, added == null ? null : computed.removedAt);
        final Map<List<Object>, Boolean> compared = heldBefore(comparedBefore,
            added == null ? null : computed.removedAt);
        final int count = added != null ? added.length : values.size();
        for (int i = 0; i < count; i++) {
            final int place = added != null ? added[i] : i;
            final List<Object> row = values.get(place);
            if (!held.containsKey(row)) {
                final List<Object> stored = cells.shared(row, 0);
                if (stored != row) {
                    values.set(place, stored);
                }
            }
            if (isAligned) {
                // The row as the next refresh compares it holds the same values mostly: its cells share theirs.
                final List<Object> comparedRow = image.get(place);
                if (!compared.containsKey(comparedRow)) {
                    final List<Object> kept = cells.shared(comparedRow, 0);
                    if (kept != comparedRow) {
                        image.set(place, kept);
                    }
                }
            }
        }
    }

    /** The rows of a list, or those at some of its places, as a set of the objects they are. */
    private static Map<List<Object>, Boolean> heldBefore(final List<List<Object>> rows, final int[] places) {
        final Map<List<Object>, Boolean> held = new IdentityHashMap<List<Object>, Boolean>();
        if (rows == null) {
            return held;
        }
        if (places == null) {
            for (final List<Object> row : rows) {
                held.put(row, Boolean.TRUE);
            }
            return held;
        }
        for (final int place : places) {
            if (place >= 0 && place < rows.size()) {
                held.put(rows.get(place), Boolean.TRUE);
            }
        }
        return held;
    }
}
