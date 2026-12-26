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

import java.util.List;

/**
 * What a filter tells a FROM source that keeps its rows in two orders - a dynamic table with a clustering key, whose
 * last refresh left them in one and which lays them out grouped by the key in another - before the source produces
 * them: that it opens with a comparison of a key column, so the grouped rows serve it. A source nothing asked
 * produces its rows in the order its refresh left, as it always did.
 */
final class GroupedRead {

    private final List<String> keyColumns;
    private boolean wanted;

    /**
     * @param keyColumns the names of the columns the source's rows are grouped by
     */
    GroupedRead(final List<String> keyColumns) {
        this.keyColumns = keyColumns;
    }

    /**
     * Asks for the grouped rows where a filter opens with a comparison of the given column.
     *
     * @param written the column's name as the filter writes it, or null for a filter that opens otherwise
     */
    void wantFor(final String written) {
        if (written != null && keyColumns.contains(ClusteringColumns.nameOf(written))) {
            wanted = true;
        }
    }

    /** Whether a filter asked for the grouped rows. */
    boolean isWanted() {
        return wanted;
    }
}
