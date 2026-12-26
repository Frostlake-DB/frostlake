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

import dev.frostlake.executor.expressions.ExpressionSource;
import dev.frostlake.executor.expressions.SourcePosition;
import dev.frostlake.functions.table.FlattenCall;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;
import dev.frostlake.types.DataType;
import dev.frostlake.types.MapType;
import dev.frostlake.types.StructuredArrayType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One run of a lateral FLATTEN of the plain kind (see {@link LateralFlatten}) over the rows to its left. The item
 * is planned as any lateral item is for the first row it is called for, which judges the call and refuses what is
 * to be refused; the run then settles what that plan found for every row - the relation answered, the literal
 * arguments, how the INPUT is read - and answers each row after it by reading the INPUT and calling the function.
 *
 * <p>A run settles only where each row's plan could not differ from the first row's: no name the rows bind is
 * spelled as an argument's text is, so a literal reads as itself and the INPUT is read either as the one name it
 * is or through the names it mentions; the INPUT's declared type gives VALUE and KEY no type of their own; and the
 * first row's plan called the function exactly once. Otherwise every row is planned, as before.
 */
final class LateralFlattenRun {

    private final LateralFlatten call;
    private final QueryExecutor executor;
    private final Map<String, Table> scope;
    private final List<Table> scopeTables;
    private final Set<String> aliasNames;
    private final Map<String, Object> enclosingRow;
    private final JoinedFlattenRows joined;
    private final Row noRow = new Row(new ArrayList<Object>());

    /** The layout the run is settled for, or null while every row is planned. */
    private LeftRowLayout settledFor;
    private boolean leftToThePlan;
    private Table answered;
    private FlattenCall flatten;
    /** The name the INPUT is, when it is one the rows bind; null when it is evaluated. */
    private String inputName;
    private ExpressionEvaluator inputEvaluator;

    /**
     * @param call         the call the item writes
     * @param executor     the executor running the stage
     * @param scope        the relations to the left, by the names the query gives them
     * @param scopeTables  the relations to the left, in combined-row order
     * @param aliasNames   the select-list aliases a row may bind
     * @param enclosingRow the names of the row the query is run for, or null
     * @param into         where the joined rows go
     */
    LateralFlattenRun(final LateralFlatten call, final QueryExecutor executor, final Map<String, Table> scope,
                      final List<Table> scopeTables, final Set<String> aliasNames,
                      final Map<String, Object> enclosingRow, final List<Row> into) {
        this.call = call;
        this.executor = executor;
        this.scope = scope;
        this.scopeTables = scopeTables;
        this.aliasNames = aliasNames;
        this.enclosingRow = enclosingRow;
        this.joined = new JoinedFlattenRows(into);
    }

    /**
     * Whether the rows of a layout are answered without a plan of their own.
     *
     * @param layout the layout of the row at hand
     * @return whether {@link #answer} serves the row
     */
    boolean settled(final LeftRowLayout layout) {
        return settledFor != null && settledFor == layout;
    }

    /**
     * Settles the run after the item was planned and read for one row.
     *
     * @param planned       the relation the plan answered
     * @param layout        the layout of the row it was planned for
     * @param names         that row's names
     * @param answeredBefore the inputs FLATTEN had answered on this thread before the plan ran
     */
    void settle(final Table planned, final LeftRowLayout layout, final Map<String, Object> names,
                final long answeredBefore) {
        settledFor = null;
        if (leftToThePlan) {
            return;
        }
        if (planned == null || planned.columnCount() != JoinedFlattenRows.WIDTH || layout.names().length == 0
                || FlattenCall.inputsAnswered() - answeredBefore != 1 || RelationShapeOnly.isActive()
                || UnreadSources.inForce()) {
            leftToThePlan = true;
            return;
        }
        final Map<String, Object> literals = new HashMap<>();
        String name = null;
        for (int i = 0; i < call.texts().size(); i++) {
            final String text = call.texts().get(i);
            if (i == call.input() && layout.holds(text.toUpperCase(Locale.ROOT))) {
                // The INPUT is one name of the row: read by it, whatever else the row binds.
                name = text.toUpperCase(Locale.ROOT);
            } else if (spelledAsAName(text, layout)) {
                leftToThePlan = true;
                return;
            } else if (i != call.input()) {
                literals.put(call.parameters().get(i), evaluated(text, call.origins().get(i), names));
            }
        }
        DataType declared;
        try {
            declared = argumentEvaluator().inferStaticType(call.inputExpression());
        } catch (final RuntimeException untold) {
            declared = null;
        }
        if (declared instanceof StructuredArrayType || declared instanceof MapType) {
            // VALUE and KEY take the type the INPUT declares for them: left to the plan, which types them.
            leftToThePlan = true;
            return;
        }
        flatten = FlattenCall.of(literals, "FLATTEN");
        inputName = name;
        inputEvaluator = name == null ? argumentEvaluator() : null;
        answered = planned;
        settledFor = layout;
    }

    /** Whether a row may bind a name spelled as an argument's text is, whatever the case. */
    private boolean spelledAsAName(final String text, final LeftRowLayout layout) {
        for (final String bound : layout.names()) {
            if (bound.equalsIgnoreCase(text)) {
                return true;
            }
        }
        for (final String alias : aliasNames) {
            if (alias.equalsIgnoreCase(text)) {
                return true;
            }
        }
        if (enclosingRow != null) {
            for (final String outer : enclosingRow.keySet()) {
                if (outer.equalsIgnoreCase(text)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** An evaluator of an argument, as the plan makes one: over no relation, typed by the relations to the left. */
    private ExpressionEvaluator argumentEvaluator() {
        final ExpressionEvaluator evaluator = new ExpressionEvaluator(new Table("DUMMY", new ArrayList<>(), false),
            executor.getFunctionRegistry(), executor.getCatalog(), executor);
        if (!scopeTables.isEmpty()) {
            evaluator.setDeclaredTypeBase(scopeTables.get(0), scope, scopeTables);
        }
        return evaluator;
    }

    private Object evaluated(final String text, final SourcePosition origin, final Map<String, Object> names) {
        final ExpressionEvaluator evaluator = argumentEvaluator();
        evaluator.setOuterLateralContext(names);
        final SourcePosition displaced = ExpressionSource.beginNested(origin);
        try {
            return evaluator.evaluate(text, noRow);
        } finally {
            ExpressionSource.end(displaced);
        }
    }

    /**
     * Answers one left row of a settled run: its rows, joined, go where the run puts them.
     *
     * @param leftRow  the row
     * @param names    the row's names
     * @param sequence the number of the input record the row is
     */
    void answer(final Row leftRow, final Map<String, Object> names, final long sequence) {
        final Object input;
        if (inputName != null) {
            input = names.get(inputName);
        } else {
            final SourcePosition displaced = ExpressionSource.beginNested(call.origins().get(call.input()));
            try {
                inputEvaluator.setOuterLateralContext(names);
                input = inputEvaluator.evaluate(call.inputExpression(), noRow);
            } finally {
                // Set back, not cleared: the next row's reading would make a cleared origin anew.
                ExpressionSource.begin(displaced);
            }
        }
        joined.begin(leftRow);
        flatten.rows(input, Long.valueOf(sequence), joined);
    }

    /** @return the relation a settled run's rows are of */
    Table answered() {
        return answered;
    }

    /** @return for each column of the function, whether the row answered last holds a value there */
    boolean[] holdsValue() {
        return joined.holdsValue();
    }
}
