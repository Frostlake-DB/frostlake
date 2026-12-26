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
 * Represents a subquery expression (scalar subquery or EXISTS)
 */
public class SubqueryExpression implements Expression {
    private final String subquery;  // SQL text of the subquery
    private SourcePosition position;
    private SourcePosition queryPosition;
    private boolean existence;
    private boolean negatedExistence;
    private boolean lateral;
    private boolean nullExtended;

    public SubqueryExpression(final String subquery) {
        this.subquery = subquery;
    }

    /** Whether the subquery is an EXISTS's body: its rows are counted and their values never read. */
    public boolean isExistence() {
        return existence;
    }

    public void setExistence(final boolean existence) {
        this.existence = existence;
    }

    /** Whether the subquery is the body of an EXISTS written under NOT, {@code NOT EXISTS (…)}. */
    public boolean isNegatedExistence() {
        return negatedExistence;
    }

    /** Marks the subquery as the body of an EXISTS written under NOT. */
    public void markNegatedExistence() {
        this.negatedExistence = true;
    }

    /** Whether the subquery is a LATERAL derived table, which reads the relations to its left one by one. */
    public boolean isLateral() {
        return lateral;
    }

    public void setLateral(final boolean lateral) {
        this.lateral = lateral;
    }

    /** Whether this is a LATERAL item a LEFT JOIN extends with NULLs. */
    public boolean isNullExtended() {
        return nullExtended;
    }

    public void setNullExtended(final boolean nullExtended) {
        this.nullExtended = nullExtended;
    }

    public String getSubquery() {
        return subquery;
    }

    /**
     * Where a refusal of the subquery's shape is anchored in the statement: its own SELECT, or the first
     * parenthesis of the call argument it is the whole of (see {@link SubqueryAnchor}).
     *
     * @return the position, or null
     */
    public SourcePosition getPosition() {
        return position;
    }

    public void setPosition(final SourcePosition position) {
        this.position = position;
    }

    /**
     * Where the subquery's own text begins in the statement, which every position inside it counts from.
     * That is its {@link #getPosition} unless the subquery is anchored elsewhere, as an EXISTS is on its
     * keyword.
     *
     * @return the position, or null
     */
    public SourcePosition getQueryPosition() {
        return queryPosition != null ? queryPosition : position;
    }

    public void setQueryPosition(final SourcePosition queryPosition) {
        this.queryPosition = queryPosition;
    }

    /**
     * Whether an expression holds a subquery anywhere outside a lambda's body.
     *
     * @param expression the expression
     * @return true when a subquery occurs in it
     */
    public static boolean occursIn(final Expression expression) {
        // Asked of an operand once for each row that builds its expression anew: a leaf, a cast and an operation of
        // two operands are read without a walk.
        if (expression.getClass() == LiteralExpression.class
                || expression.getClass() == ColumnReferenceExpression.class) {
            return false;
        }
        if (expression.getClass() == CastExpression.class) {
            return occursIn(((CastExpression) expression).getExpression());
        }
        if (expression.getClass() == BinaryOperationExpression.class
                && ((BinaryOperationExpression) expression).getEscape() == null) {
            return occursIn(((BinaryOperationExpression) expression).getLeft())
                || occursIn(((BinaryOperationExpression) expression).getRight());
        }
        final SubqueryCollectWalk walk = new SubqueryCollectWalk();
        expression.accept(walk);
        return !walk.subqueries().isEmpty();
    }

    @Override
    public <T> T accept(final ExpressionVisitor<T> visitor) {
        return visitor.visitSubquery(this);
    }

    @Override
    public String toString() {
        return "(" + subquery + ")";
    }
}
