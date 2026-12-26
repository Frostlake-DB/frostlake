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

package dev.frostlake.executor.expressions;

/**
 * Where a column reference reads its value in an evaluator's rows, settled once for the reference's node: the
 * position the reference resolved to for an earlier row by a way no row decides - a column of the evaluator's own
 * relation, or of the joined relations at an offset already resolved. A reference found only after the row around
 * a subquery was looked in and did not hold it reads the same position while there is no such row.
 *
 * <p>What a row can still decide is asked of each row where the record is used: a result held for the reference,
 * a lambda's parameter of its name, a row narrower than the position (see
 * {@code ExpressionEvaluatorVisitor#settledValue}).
 */
final class SettledColumnRead {

    private final int offset;
    private final boolean pastOuterRow;

    /**
     * @param offset       the position in the row
     * @param pastOuterRow whether the reference was found after the row around a subquery was looked in
     */
    SettledColumnRead(final int offset, final boolean pastOuterRow) {
        this.offset = offset;
        this.pastOuterRow = pastOuterRow;
    }

    /** @return the position in the row */
    int offset() {
        return offset;
    }

    /** @return whether the position stands only while no row around a subquery is given */
    boolean pastOuterRow() {
        return pastOuterRow;
    }
}
