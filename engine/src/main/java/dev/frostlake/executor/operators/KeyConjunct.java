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
package dev.frostlake.executor.operators;

import dev.frostlake.executor.expressions.BinaryOperator;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.storage.ChunkValueKind;

/**
 * One leading conjunct of a WHERE that reads one column of the scanned relation and literals, and nothing else: a
 * comparison of the column with a literal, a membership of it in a list of literals, or a BETWEEN over two (see
 * {@link ChunkSkipping}).
 */
final class KeyConjunct {

    /** The conjunct as the WHERE holds it. */
    final Expression conjunct;
    /** The column reference it reads. */
    final ColumnReferenceExpression reference;
    /** The position of that column in a scanned row. */
    int column = -1;
    /**
     * For a comparison that orders its operands plainly, the comparison as written with the column on its left;
     * null for any other conjunct.
     */
    BinaryOperator ordering;
    /** The kind the plain comparison orders, with {@link #ordering}. */
    ChunkValueKind kind;
    /** The literal's value the plain comparison reads, of that kind. */
    Object literal;

    KeyConjunct(final Expression conjunct, final ColumnReferenceExpression reference) {
        this.conjunct = conjunct;
        this.reference = reference;
    }
}
