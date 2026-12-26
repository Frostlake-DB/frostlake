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
import dev.frostlake.executor.expressions.SqlTruth;
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.executor.operators.RowExpressionEvaluator;
import dev.frostlake.executor.operators.WhereOperator;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.ScannedRows;

import java.util.ArrayList;
import java.util.List;

/**
 * The WHERE of an UPDATE or a DELETE over its target's rows. Where the rows are the table's as its scan handed them
 * over, the chunks whose statistics of the clustering key prove the condition FALSE for every row are left unread, as
 * a SELECT's filter leaves them (see {@link ChunkSkipping}): the rows kept, their order and what a row's evaluation
 * raises are the same.
 */
final class TargetRowFilter {

    private final ExpressionEvaluator evaluator;
    private final Expression condition;

    TargetRowFilter(final ExpressionEvaluator evaluator, final Expression condition) {
        this.evaluator = evaluator;
        this.condition = condition;
    }

    /**
     * @param rows the target's rows
     * @return those the condition is TRUE for, in their order
     */
    List<Row> keptOf(final List<Row> rows) {
        final ChunkSkipping skipping = ChunkSkipping.over(condition, rows, new RowExpressionEvaluator() {
            @Override
            public Object evaluate(final Expression expression, final Row row) {
                return evaluator.evaluate(expression, row);
            }
        }, evaluator);
        final List<Row> kept = new ArrayList<>();
        long evaluated = 0;
        for (int i = 0; i < rows.size(); i++) {
            if (skipping != null && i % ScannedRows.CHUNK_ROWS == 0 && skipping.skips(i / ScannedRows.CHUNK_ROWS)) {
                i += ScannedRows.CHUNK_ROWS - 1;
                continue;
            }
            final Row row = rows.get(i);
            evaluated++;
            WhereOperator.noteEvaluated();
            if (SqlTruth.isTrue(evaluator.evaluate(condition, row))) {
                kept.add(row);
            }
        }
        if (skipping != null) {
            skipping.done(evaluated, kept.size());
        }
        return kept;
    }
}
