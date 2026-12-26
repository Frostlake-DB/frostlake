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

import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.values.RelationStatistics;

/**
 * The statistics of a dynamic table, which stores its rows: those of the refresh read, whose every row reaches the
 * relation and whose every column is stored. What the tables its query reads hold now says nothing of them.
 */
final class RefreshedStatistics implements RelationStatistics {

    private final DynamicTableRefresh refresh;

    /**
     * @param refresh the refresh whose rows are read
     */
    RefreshedStatistics(final DynamicTableRefresh refresh) {
        this.refresh = refresh;
    }

    @Override
    public boolean readsWithinStatistics() {
        return true;
    }

    @Override
    public Long sourceRowCount() {
        return Long.valueOf(refresh.size());
    }

    @Override
    public boolean passesStoredColumn(final int index) {
        return true;
    }
}
