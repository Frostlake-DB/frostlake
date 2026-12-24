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

import dev.frostlake.types.DataType;

/**
 * What a cast's node settles for every row it is evaluated for, read once: that its source's static type is one
 * the cast takes - the twelve refusals a cast judges from its node and its operand's static type alone, which
 * were judged again for every row - that its operand was marked as one whose folded value the cast converts, and
 * the type its target text names, which was parsed again for every row, several times.
 *
 * <p>The source is recorded as checked only once every check has passed for a row, so a cast that is refused is
 * refused for each row that reaches it, as before. The visitor that holds the facts drops them when the relations
 * its references resolve in change, and neither records nor reads them inside a lambda's body.
 */
final class CastFacts {

    private boolean sourceChecked;
    private boolean operandMarked;
    private DataType target;
    private boolean stepPrecisionSettled;
    private int stepPrecision;
    private String targetMapping;

    /** @return whether every source check has passed for a row */
    boolean sourceChecked() {
        return sourceChecked;
    }

    /** Records that every source check has passed. */
    void settleSourceChecked() {
        sourceChecked = true;
    }

    /**
     * Whether the operand is still to be marked: true for the first asking, false after it.
     *
     * @return whether this is the first asking
     */
    boolean marksOperand() {
        if (operandMarked) {
            return false;
        }
        operandMarked = true;
        return true;
    }

    /**
     * The type the cast's target text names, parsed for an earlier row while a bare TIMESTAMP meant what it means
     * now: the text is the node's, and the session's mapping is all else its parsing reads.
     *
     * @param timestampMapping the flavour a bare TIMESTAMP means now
     * @return the type, or null where it is to be parsed
     */
    DataType target(final String timestampMapping) {
        return target != null && targetMapping.equals(timestampMapping) ? target : null;
    }

    /** Keeps the type the target text was parsed to under a mapping. */
    void holdTarget(final DataType parsed, final String timestampMapping) {
        target = parsed;
        targetMapping = timestampMapping;
    }

    /** @return whether {@link #stepPrecision} was settled */
    boolean stepPrecisionSettled() {
        return stepPrecisionSettled;
    }

    /**
     * The precision the cast's source is tagged by where it reads its recursive query's step, 0 for any other
     * source: read from the relations the source's references resolve in, which no row changes.
     *
     * @return the precision
     */
    int stepPrecision() {
        return stepPrecision;
    }

    /** Settles the precision the cast's source is tagged by. */
    void settleStepPrecision(final int precision) {
        stepPrecision = precision;
        stepPrecisionSettled = true;
    }
}
