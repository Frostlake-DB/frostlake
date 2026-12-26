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

import dev.frostlake.executor.expressions.CastExpression;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.ExpressionEvaluatorVisitor;
import dev.frostlake.storage.Row;

import java.util.HashSet;
import java.util.Set;

/**
 * The select-list aliases a lateral item's left rows cannot compute because the name they read is answered by
 * none of those rows: {@code f.value::VARCHAR AS v} beside {@code LATERAL FLATTEN(…) f} reads the lateral's own
 * output. Such an alias is tried for the first row and found unanswered; it is not tried again for the rows after
 * it, each of which would raise the same refusal to be caught.
 *
 * <p>Only an alias whose whole expression is one column reference, bare or under casts, is remembered, and only
 * when its failure was that name's: the evaluation counted a name no relation in scope answers, and the one it
 * counted last is the alias's own reference (see {@link ExpressionEvaluatorVisitor#unansweredNames} and
 * {@link ExpressionEvaluatorVisitor#lastUnansweredName}). Nothing is read of a row and nothing is drawn before that
 * name is looked up, and the lookup asks the names in scope, which are the same for every row of the relation: so
 * what it answered for one row it answers for all of them. A cast that fails over a value a row holds is not
 * remembered, as another row's value may convert. Nor is a name that another select alias could come to answer
 * once that alias is computed, a positional reference or a sequence's NEXTVAL; and rows of another width start
 * afresh, their names being counted by width.
 */
final class UnansweredAliases {

    /** Every alias of the select list, as the rows' names hold them. */
    private final Set<String> aliasNames;
    /** The aliases found unanswered for a row of {@link #width} values. */
    private final Set<String> unanswered = new HashSet<>();
    /** The aliases that failed for a row and are of no shape to be remembered. */
    private final Set<String> judgedOtherwise = new HashSet<>();
    private int width = -1;
    /** The names this thread had found unanswered when the alias now tried was begun. */
    private long unansweredBefore;

    /**
     * @param aliasNames every alias of the select list
     */
    UnansweredAliases(final Set<String> aliasNames) {
        this.aliasNames = aliasNames;
    }

    /**
     * Whether an alias is known to be unanswered for a row.
     *
     * @param alias the alias
     * @param row   the left row it would be computed for
     * @return whether computing it can only fail as it did before
     */
    boolean holds(final String alias, final Row row) {
        return row.getValues().size() == width && unanswered.contains(alias);
    }

    /** Marks the start of an alias's evaluation, so that {@link #note} can tell what made it fail. */
    void trying() {
        unansweredBefore = ExpressionEvaluatorVisitor.unansweredNames();
    }

    /**
     * Records that the alias begun at {@link #trying} could not be computed for a row.
     *
     * @param alias      the alias
     * @param expression the text of its expression
     * @param row        the left row it failed for
     */
    void note(final String alias, final String expression, final Row row) {
        if (ExpressionEvaluatorVisitor.unansweredNames() == unansweredBefore) {
            // Its name was answered: what failed is the row's value, and another row's may not.
            return;
        }
        if (row.getValues().size() != width) {
            unanswered.clear();
            width = row.getValues().size();
        }
        if (judgedOtherwise.contains(alias)) {
            return;
        }
        if (readsOneNameAlone(alias, expression)) {
            unanswered.add(alias);
        } else {
            judgedOtherwise.add(alias);
        }
    }

    /**
     * Whether an alias's expression is one column reference under casts, the one just found unanswered, whose name
     * no other alias could answer.
     */
    private boolean readsOneNameAlone(final String alias, final String expression) {
        Expression node;
        try {
            node = ExpressionEvaluator.parse(expression);
        } catch (final RuntimeException unparsed) {
            return false;
        }
        while (node instanceof CastExpression) {
            node = ((CastExpression) node).getExpression();
        }
        if (!(node instanceof ColumnReferenceExpression)) {
            return false;
        }
        final ColumnReferenceExpression reference = (ColumnReferenceExpression) node;
        if (reference != ExpressionEvaluatorVisitor.lastUnansweredName()) {
            // Another name went unanswered, or the text was parsed anew: not known to be this alias's own.
            return false;
        }
        final String column = unquoted(reference.getColumnName());
        if (reference.getPositionalOrdinal() > 0 || column.startsWith("$") || "NEXTVAL".equalsIgnoreCase(column)
                || "CURRVAL".equalsIgnoreCase(column)) {
            return false;
        }
        final String qualified = reference.isQualified() ? reference.getTableName() + "." + column : column;
        for (final String other : aliasNames) {
            if (other.equals(alias)) {
                continue;
            }
            final String name = unquoted(other);
            if (name.equalsIgnoreCase(column) || name.equalsIgnoreCase(qualified)) {
                return false;
            }
        }
        return true;
    }

    private static String unquoted(final String name) {
        return name.length() > 1 && name.startsWith("\"") && name.endsWith("\"")
            ? name.substring(1, name.length() - 1) : name;
    }
}
