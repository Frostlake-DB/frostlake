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

import dev.frostlake.executor.expressions.DateTimeUnitSlot;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.types.DataType;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What one expression of a select under an aggregation policy could show of a single row. It offends where it calls an
 * aggregate that hands back a row's own value, and where it computes one value from a group's key and its aggregates in
 * a way that tells the key of a group too small to be shown: only sums, differences, concatenations and a few text
 * and rounding functions may stand around a key beside an aggregate.
 */
final class AggregationLeakWalk {

    private final QueryExecutor executor;
    private final ExpressionEvaluator typing;
    private final List<Table> relations = new ArrayList<>();
    private final Map<String, Table> aliases;
    /** The columns read outside every aggregate, and those an aggregate reads through a function. */
    private final Set<String> keys = new HashSet<>();
    private final Set<String> computedArguments = new HashSet<>();
    private boolean leaking;
    private boolean aggregated;
    private boolean keyComputed;

    /**
     * @param executor  the executor, whose functions tell an aggregate
     * @param typing    types an expression over the select's relations
     * @param relations the relations the select reads
     * @param aliases   the names it gives them
     */
    AggregationLeakWalk(final QueryExecutor executor, final ExpressionEvaluator typing, final List<Table> relations,
                        final Map<String, Table> aliases) {
        this.executor = executor;
        this.typing = typing;
        this.aliases = aliases;
        // The key of a relation no policy guards may be told.
        for (final Table relation : relations) {
            if (!executor.aggregationFloors(relation).isEmpty()) {
                this.relations.add(relation);
            }
        }
    }

    /**
     * Whether an expression could show one row's own value.
     *
     * @param expression the expression
     * @return true where the policy refuses it
     */
    boolean offends(final ParseTree expression) {
        readsKey(expression);
        if (leaking) {
            return true;
        }
        if (!aggregated || keys.isEmpty()) {
            return false;
        }
        for (final String column : computedArguments) {
            if (keys.contains(column)) {
                return true;
            }
        }
        return keyComputed;
    }

    /** Walks an expression; answers whether a column stands in it outside every aggregate and window call. */
    private boolean readsKey(final ParseTree node) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return false;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String column = columnOf((FrostlakeParser.QualifiedNameExprContext) node);
            if (column != null) {
                keys.add(column);
            }
            return column != null;
        }
        final ParserRuleContext name = callName(node);
        if (name != null && holdsWindow(node)) {
            // The window call shows values of the grouped rows; what its arguments aggregate is computed below it.
            aggregated = true;
            rejectAggregates(node);
            return false;
        }
        if (name != null && isAggregate(node, name)) {
            aggregated = true;
            leaking = leaking || !AggregationPolicyRules.allows(spelled(name), isDistinct(node));
            noteComputed(node, name, false);
            return false;
        }
        boolean read = false;
        final int unit = name == null ? -1 : DateTimeUnitSlot.positionIn(spelled(name));
        for (int i = 0; i < node.getChildCount(); i++) {
            final ParseTree child = node.getChild(i);
            if (child == name) {
                continue;
            }
            read |= unit >= 0 && child instanceof FrostlakeParser.FunctionArgListContext
                ? readsKeyBeside(child, unit) : readsKey(child);
        }
        if (read && !keepsKeyWhole(node, name)) {
            keyComputed = true;
        }
        return read;
    }

    /** The arguments of a date function, the word in its unit slot left out. */
    private boolean readsKeyBeside(final ParseTree arguments, final int unit) {
        boolean read = false;
        int position = 0;
        for (int i = 0; i < arguments.getChildCount(); i++) {
            if (arguments.getChild(i) instanceof FrostlakeParser.FunctionArgContext) {
                if (position != unit) {
                    read |= readsKey(arguments.getChild(i));
                }
                position++;
            }
        }
        return read;
    }

    /** Whether a node computes nothing of a key that an aggregate beside it may not stand with. */
    private boolean keepsKeyWhole(final ParseTree node, final ParserRuleContext name) {
        if (node instanceof FrostlakeParser.BooleanExprContext) {
            return node instanceof FrostlakeParser.ValueExprContext;
        }
        if (!(node instanceof FrostlakeParser.ExpressionContext)) {
            return true;   // a list or a clause of the expression above it, which is judged itself
        }
        if (node instanceof FrostlakeParser.ParenExprContext || node instanceof FrostlakeParser.AdditiveExprContext) {
            return true;
        }
        if (node instanceof FrostlakeParser.CastExprContext) {
            return isSameType((FrostlakeParser.CastExprContext) node,
                ((FrostlakeParser.CastExprContext) node).expression());
        }
        if (node instanceof FrostlakeParser.CastExpr2Context) {
            return isSameType((FrostlakeParser.CastExpr2Context) node,
                ((FrostlakeParser.CastExpr2Context) node).expression());
        }
        return name != null && AggregationPolicyRules.keepsKey(spelled(name));
    }

    private boolean isSameType(final ParserRuleContext cast, final ParserRuleContext value) {
        try {
            final DataType to = typing.inferStaticType(ExpressionEvaluator.parse(ParseTreeText.getOriginalText(cast)));
            final DataType from = typing.inferStaticType(ExpressionEvaluator.parse(
                ParseTreeText.getOriginalText(value)));
            return to != null && from != null && to.toString().equals(from.toString());
        } catch (final RuntimeException untyped) {
            return false;
        }
    }

    /** Notes the columns an aggregate's arguments read through an operation that computes something of them. */
    private void noteComputed(final ParseTree node, final ParserRuleContext own, final boolean computed) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String column = computed ? columnOf((FrostlakeParser.QualifiedNameExprContext) node) : null;
            if (column != null) {
                computedArguments.add(column);
            }
            return;
        }
        final ParserRuleContext name = callName(node);
        final boolean below = computed || name != own && !keepsKeyWhole(node, name);
        for (int i = 0; i < node.getChildCount(); i++) {
            if (node.getChild(i) != name) {
                noteComputed(node.getChild(i), own, below);
            }
        }
    }

    /** Notes an aggregate that shows a row's own value among a window call's arguments. */
    private void rejectAggregates(final ParseTree node) {
        for (int i = 0; i < node.getChildCount(); i++) {
            final ParseTree child = node.getChild(i);
            if (child instanceof FrostlakeParser.OverClauseContext
                    || child instanceof FrostlakeParser.SelectStatementContext) {
                continue;
            }
            final ParserRuleContext name = callName(child);
            if (name != null && !holdsWindow(child) && isAggregate(child, name)
                    && !AggregationPolicyRules.allows(spelled(name), isDistinct(child))) {
                leaking = true;
            }
            rejectAggregates(child);
        }
    }

    /** The name of the column of a guarded relation a reference reads; null for an alias or another name. */
    private String columnOf(final FrostlakeParser.QualifiedNameExprContext reference) {
        final List<FrostlakeParser.NamePartContext> parts = reference.qualifiedName().namePart();
        final String column = parts.isEmpty()
            ? ParseTreeText.namePartText(reference.qualifiedName().nameStartPart())
            : ParseTreeText.namePartText(parts.get(parts.size() - 1));
        final Table named = parts.isEmpty() ? null : aliases.get(parts.size() == 1
            ? ParseTreeText.namePartText(reference.qualifiedName().nameStartPart())
            : ParseTreeText.namePartText(parts.get(parts.size() - 2)));
        for (final Table relation : relations) {
            if ((named == null || named == relation) && relation.hasColumn(column)) {
                return column.toUpperCase(Locale.ROOT);
            }
        }
        return null;
    }

    private static ParserRuleContext callName(final ParseTree node) {
        if (node instanceof FrostlakeParser.FunctionCallExprContext) {
            return ((FrostlakeParser.FunctionCallExprContext) node).functionName();
        }
        if (node instanceof FrostlakeParser.FunctionCallStarExprContext) {
            return ((FrostlakeParser.FunctionCallStarExprContext) node).functionName();
        }
        if (node instanceof FrostlakeParser.FunctionCallNamedArgsExprContext) {
            return ((FrostlakeParser.FunctionCallNamedArgsExprContext) node).functionName();
        }
        return node instanceof FrostlakeParser.FunctionCallMixedArgsExprContext
            ? ((FrostlakeParser.FunctionCallMixedArgsExprContext) node).functionName() : null;
    }

    private static boolean holdsWindow(final ParseTree call) {
        for (int i = 0; i < call.getChildCount(); i++) {
            if (call.getChild(i) instanceof FrostlakeParser.OverClauseContext) {
                return true;
            }
        }
        return false;
    }

    private boolean isAggregate(final ParseTree call, final ParserRuleContext name) {
        return executor.getFunctionRegistry().hasAggregateFunction(spelled(name))
            && (!(call instanceof FrostlakeParser.FunctionCallExprContext)
                || executor.callChoosesAggregate((FrostlakeParser.FunctionCallExprContext) call));
    }

    private static boolean isDistinct(final ParseTree call) {
        return call instanceof FrostlakeParser.FunctionCallExprContext
            && ((FrostlakeParser.FunctionCallExprContext) call).DISTINCT() != null
            || call instanceof FrostlakeParser.FunctionCallStarExprContext
            && ((FrostlakeParser.FunctionCallStarExprContext) call).DISTINCT() != null;
    }

    private static String spelled(final ParserRuleContext name) {
        return name.getText().toUpperCase(Locale.ROOT);
    }
}
