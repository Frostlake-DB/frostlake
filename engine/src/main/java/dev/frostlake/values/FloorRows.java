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
package dev.frostlake.values;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Which rows of a relation an aggregation policy counts, and which row of the guarded relation each of them stands for:
 * a join repeats a row, and a UNION ALL sets rows of other arms beside the guarded arm's. A row is known by its values,
 * and as many rows alike stand for as many guarded ones. They are known once the relation has run.
 */
public final class FloorRows {

    private Map<List<Object>, List<Object>> held;

    /** Forgets the rows of a run before, as another begins. */
    public void begin() {
        held = new HashMap<>();
    }

    /**
     * Takes one row.
     *
     * @param values the row's values, laid out as the relation is
     * @param row    what tells the guarded row it stands for from every other
     */
    public void add(final List<Object> values, final Object row) {
        final List<Object> key = new ArrayList<>(values);
        List<Object> rows = held.get(key);
        if (rows == null) {
            rows = new ArrayList<>();
            held.put(key, rows);
        }
        if (!rows.contains(row)) {
            rows.add(row);
        }
    }

    /** Whether the relation has run. */
    public boolean isKnown() {
        return held != null;
    }

    /**
     * The guarded rows that rows of these values stand for.
     *
     * @param values a row's values
     * @return what tells each of them from every other; empty for a row the policy does not count
     */
    public List<Object> rowsOf(final List<Object> values) {
        final List<Object> rows = held.get(values);
        return rows == null ? Collections.<Object>emptyList() : rows;
    }
}
