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

import dev.frostlake.metastore.model.JoinedRelations;
import dev.frostlake.metastore.model.Table;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The relations a scope's row is drawn from, by the names the scope reads them by, with what its joins make of them.
 */
public final class ScopeRelations extends LinkedHashMap<String, Table> {

    private static final long serialVersionUID = 1L;

    private transient JoinedRelations joined;

    /**
     * Records the join the row comes from.
     *
     * @param relations its record, or null where the row is of one relation
     */
    public void joinedAs(final JoinedRelations relations) {
        this.joined = relations;
    }

    /** The relations an outer join of the scope extends with NULLs, whose columns may answer one. */
    List<Table> nullExtended() {
        final List<Table> extended = new ArrayList<>();
        if (joined != null) {
            for (final Map.Entry<String, Table> relation : entrySet()) {
                if (relation.getValue() != null && joined.isNullExtended(relation.getValue())) {
                    extended.add(relation.getValue());
                }
            }
        }
        return extended;
    }
}
