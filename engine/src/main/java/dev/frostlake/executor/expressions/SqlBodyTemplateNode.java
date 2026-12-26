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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A place of an expression that leads to a parameter's literal, or is one: the node read there, and the places below
 * it that lead on. A node none of whose places lead on is shared by every expression rebuilt.
 */
final class SqlBodyTemplateNode {

    private final Expression node;

    /** The parameter whose literal stands here, or -1. */
    private final int parameter;

    /** The places below, in the order {@link #childrenOf} lists them, null for one that leads nowhere. */
    private final SqlBodyTemplateNode[] below;

    /** What a node read in several places is counted as among those that are, or -1. */
    private int shared = -1;

    private SqlBodyTemplateNode(final Expression node, final int parameter, final SqlBodyTemplateNode[] below) {
        this.node = node;
        this.parameter = parameter;
        this.below = below;
    }

    /**
     * The place of an expression, followed down to the literals standing at the given places.
     *
     * @param node       the expression
     * @param places     where each parameter's literal stands
     * @param parameters the parameter each place is one of, index-aligned
     * @param found      told the literal met at each place
     * @param read       the places of the expressions followed already, by identity: a simple CASE reads its operand
     *                   once for each WHEN
     * @param sharedSoFar holds the count of the nodes read in several places
     * @return the place, or null where no literal is met below
     */
    static SqlBodyTemplateNode leadingTo(final Expression node, final List<SourcePosition> places,
                                         final List<Integer> parameters, final Expression[] found,
                                         final Map<Expression, SqlBodyTemplateNode> read, final int[] sharedSoFar) {
        if (node == null) {
            return null;
        }
        final SqlBodyTemplateNode known = read.get(node);
        if (known != null) {
            if (known.shared < 0) {
                known.shared = sharedSoFar[0]++;
            }
            return known;
        }
        final SqlBodyTemplateNode place;
        if (node.getClass() == LiteralExpression.class) {
            place = literalAt((LiteralExpression) node, places, parameters, found);
        } else {
            place = leadingBelow(node, places, parameters, found, read, sharedSoFar);
        }
        if (place != null) {
            read.put(node, place);
        }
        return place;
    }

    private static SqlBodyTemplateNode literalAt(final LiteralExpression node, final List<SourcePosition> places,
                                                 final List<Integer> parameters, final Expression[] found) {
        final SourcePosition at = node.getPosition();
        for (int i = 0; at != null && i < places.size(); i++) {
            if (at.getLine() == places.get(i).getLine()
                    && at.getCharPositionInLine() == places.get(i).getCharPositionInLine()) {
                if (found[i] != null) {
                    // Two nodes read of one literal: the expression keeps it in more than its place.
                    throw new IllegalStateException("a literal read twice");
                }
                found[i] = node;
                return new SqlBodyTemplateNode(node, parameters.get(i).intValue(), null);
            }
        }
        return null;
    }

    private static SqlBodyTemplateNode leadingBelow(final Expression node, final List<SourcePosition> places,
                                                    final List<Integer> parameters, final Expression[] found,
                                                    final Map<Expression, SqlBodyTemplateNode> read,
                                                    final int[] sharedSoFar) {
        final List<Expression> children = childrenOf(node);
        if (children == null) {
            return null;
        }
        final SqlBodyTemplateNode[] below = new SqlBodyTemplateNode[children.size()];
        boolean leads = false;
        for (int i = 0; i < below.length; i++) {
            below[i] = leadingTo(children.get(i), places, parameters, found, read, sharedSoFar);
            leads = leads || below[i] != null;
        }
        return leads ? new SqlBodyTemplateNode(node, -1, below) : null;
    }

    /** The expressions a node is written over, or null for a kind of node that is not rebuilt. */
    private static List<Expression> childrenOf(final Expression node) {
        final List<Expression> children = new ArrayList<Expression>();
        if (node.getClass() == CastExpression.class) {
            children.add(((CastExpression) node).getExpression());
        } else if (node.getClass() == BinaryOperationExpression.class) {
            children.add(((BinaryOperationExpression) node).getLeft());
            children.add(((BinaryOperationExpression) node).getRight());
            children.add(((BinaryOperationExpression) node).getEscape());
        } else if (node.getClass() == UnaryOperationExpression.class) {
            children.add(((UnaryOperationExpression) node).getOperand());
        } else if (node.getClass() == IsNullExpression.class) {
            children.add(((IsNullExpression) node).getOperand());
        } else if (node.getClass() == BetweenExpression.class) {
            children.add(((BetweenExpression) node).getValue());
            children.add(((BetweenExpression) node).getLower());
            children.add(((BetweenExpression) node).getUpper());
        } else if (node.getClass() == InExpression.class && !((InExpression) node).hasSubquery()) {
            children.add(((InExpression) node).getValue());
            children.addAll(((InExpression) node).getValues());
        } else if (node.getClass() == CaseExpression.class) {
            for (final WhenClause when : ((CaseExpression) node).getWhenClauses()) {
                children.add(when.getCondition());
                children.add(when.getResult());
            }
            children.add(((CaseExpression) node).getElseExpression());
        } else if (node.getClass() == FunctionCallExpression.class) {
            final FunctionCallExpression call = (FunctionCallExpression) node;
            if (call.getNameExpression() != null || call.isStar() || call.getWithinGroupKeys() != null
                    || call.getWithinGroupOrdered() != null) {
                return null;
            }
            children.addAll(call.getArguments());
        } else {
            return null;
        }
        return children;
    }

    /**
     * The expression here with each parameter's literal in place.
     *
     * @param values each parameter's literal
     * @param made   the nodes read in several places that are rebuilt already, by their count
     * @return the expression, its nodes that lead to a literal its own
     */
    Expression with(final LiteralExpression[] values, final Expression[] made) {
        if (shared >= 0 && made[shared] != null) {
            return made[shared];
        }
        final Expression rebuilt = rebuilt(values, made);
        if (shared >= 0) {
            made[shared] = rebuilt;
        }
        return rebuilt;
    }

    private Expression rebuilt(final LiteralExpression[] values, final Expression[] made) {
        if (parameter >= 0) {
            final LiteralExpression value = values[parameter];
            final LiteralExpression placed = new LiteralExpression(value.getValue(), value.getType());
            placed.setPosition(((LiteralExpression) node).getPosition());
            return placed;
        }
        if (node instanceof CastExpression) {
            return castOver((CastExpression) node, below[0].with(values, made));
        }
        if (node instanceof BinaryOperationExpression) {
            return operationOver((BinaryOperationExpression) node, values, made);
        }
        if (node instanceof UnaryOperationExpression) {
            final UnaryOperationExpression unary = (UnaryOperationExpression) node;
            final UnaryOperationExpression copy =
                new UnaryOperationExpression(unary.getOperator(), below[0].with(values, made));
            copy.setPosition(unary.getPosition());
            return copy;
        }
        if (node instanceof IsNullExpression) {
            final IsNullExpression test = (IsNullExpression) node;
            final IsNullExpression copy = new IsNullExpression(below[0].with(values, made), test.isNot());
            copy.setPosition(test.getPosition());
            return copy;
        }
        if (node instanceof BetweenExpression) {
            final BetweenExpression between = (BetweenExpression) node;
            final BetweenExpression copy = new BetweenExpression(child(0, between.getValue(), values, made),
                child(1, between.getLower(), values, made), child(2, between.getUpper(), values, made), between.isNot());
            copy.setPosition(between.getPosition());
            return copy;
        }
        if (node instanceof InExpression) {
            final InExpression in = (InExpression) node;
            final InExpression copy = new InExpression(child(0, in.getValue(), values, made),
                children(1, in.getValues(), values, made), in.isNot());
            copy.setPosition(in.getPosition());
            return copy;
        }
        if (node instanceof CaseExpression) {
            return caseOver((CaseExpression) node, values, made);
        }
        final FunctionCallExpression call = (FunctionCallExpression) node;
        return call.over(children(0, call.getArguments(), values, made));
    }

    private Expression child(final int index, final Expression shared, final LiteralExpression[] values,
                             final Expression[] made) {
        return below[index] == null ? shared : below[index].with(values, made);
    }

    private List<Expression> children(final int from, final List<Expression> shared,
                                      final LiteralExpression[] values, final Expression[] made) {
        final List<Expression> children = new ArrayList<Expression>(shared.size());
        for (int i = 0; i < shared.size(); i++) {
            children.add(child(from + i, shared.get(i), values, made));
        }
        return children;
    }

    private static CastExpression castOver(final CastExpression cast, final Expression operand) {
        final CastExpression copy = new CastExpression(operand, cast.getTargetType(), cast.isTryMode(),
            cast.getDeclaredTarget(), cast.getFieldsModifier());
        copy.setPosition(cast.getPosition());
        if (cast.isTypedLiteral()) {
            copy.markTypedLiteral();
        }
        if (cast.isBlockBinding()) {
            copy.markBlockBinding();
        }
        return copy;
    }

    private BinaryOperationExpression operationOver(final BinaryOperationExpression operation,
                                                    final LiteralExpression[] values, final Expression[] made) {
        final BinaryOperationExpression copy = new BinaryOperationExpression(
            child(0, operation.getLeft(), values, made), operation.getOperator(),
            child(1, operation.getRight(), values, made), child(2, operation.getEscape(), values, made));
        copy.setPosition(operation.getPosition());
        if (operation.isSimpleCaseTest()) {
            copy.markSimpleCaseTest();
        }
        if (operation.isBangSpelled()) {
            copy.markBangSpelled();
        }
        if (operation.isWrittenInParentheses()) {
            copy.markWrittenInParentheses();
        }
        return copy;
    }

    private CaseExpression caseOver(final CaseExpression written, final LiteralExpression[] values,
                                    final Expression[] made) {
        final List<WhenClause> whens = new ArrayList<WhenClause>(written.getWhenClauses().size());
        int at = 0;
        for (final WhenClause when : written.getWhenClauses()) {
            whens.add(new WhenClause(child(at, when.getCondition(), values, made),
                child(at + 1, when.getResult(), values, made), when.isOperandMatch()));
            at += 2;
        }
        return new CaseExpression(whens, child(at, written.getElseExpression(), values, made));
    }
}
