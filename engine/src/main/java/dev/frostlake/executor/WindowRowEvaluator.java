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

import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The evaluator a window computation reads the rows of one relation with, kept from row to row. */
final class WindowRowEvaluator {

    private final ExpressionEvaluator evaluator;
    private final Table table;
    private final Map<String, Table> aliasToTable;
    private final List<Table> allTables;
    /** Whether each sort key read so far is a VARIANT by its declared type. */
    private final Map<String, Boolean> variantKeys = new HashMap<>();
    private boolean reading;

    WindowRowEvaluator(final ExpressionEvaluator evaluator, final Table table, final Map<String, Table> aliasToTable,
                       final List<Table> allTables) {
        this.evaluator = evaluator;
        this.table = table;
        this.aliasToTable = aliasToTable;
        this.allTables = allTables;
    }

    /** Whether it reads this relation by these names, and is not in the middle of a row. */
    boolean reads(final Table read, final Map<String, Table> names, final List<Table> relations) {
        return !reading && table == read && aliasToTable == names && allTables == relations;
    }

    /** Whether a sort key is a VARIANT, or null before {@link #rememberVariantKey} told. */
    Boolean variantKey(final String key) {
        return variantKeys.get(key);
    }

    void rememberVariantKey(final String key, final Boolean variant) {
        variantKeys.put(key, variant);
    }

    Object evaluate(final String text, final Row row, final Map<String, Object> lateralAliases) {
        reading = true;
        try {
            evaluator.setOuterLateralContext(lateralAliases);
            return evaluator.evaluate(text, row);
        } finally {
            reading = false;
        }
    }

    /** What a parsed key reads over one row, no alias standing beside it. */
    Object evaluate(final Expression key, final Row row) {
        reading = true;
        try {
            evaluator.setOuterLateralContext(null);
            return evaluator.evaluate(key, row);
        } finally {
            reading = false;
        }
    }
}
