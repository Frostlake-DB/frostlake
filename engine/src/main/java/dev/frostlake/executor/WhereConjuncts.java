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

import dev.frostlake.parser.FrostlakeParser;

import java.util.List;

/** The conjuncts of a condition: what its ANDs join, read through parentheses. */
final class WhereConjuncts {

    private WhereConjuncts() {
    }

    /**
     * Collects the conjuncts of a condition, in the order written.
     *
     * @param predicate the condition
     * @param into      takes each conjunct
     */
    static void collect(final FrostlakeParser.BooleanExprContext predicate,
                        final List<FrostlakeParser.BooleanExprContext> into) {
        if (predicate instanceof FrostlakeParser.AndExprContext) {
            collect(((FrostlakeParser.AndExprContext) predicate).booleanExpr(0), into);
            collect(((FrostlakeParser.AndExprContext) predicate).booleanExpr(1), into);
            return;
        }
        if (predicate instanceof FrostlakeParser.ValueExprContext
                && ((FrostlakeParser.ValueExprContext) predicate).expression()
                    instanceof FrostlakeParser.ParenExprContext) {
            collect(((FrostlakeParser.ParenExprContext) ((FrostlakeParser.ValueExprContext) predicate)
                .expression()).booleanExpr(), into);
            return;
        }
        into.add(predicate);
    }
}
