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

import dev.frostlake.executor.AmbiguousColumnException;
import dev.frostlake.executor.ExpressionEvaluator;
import dev.frostlake.executor.InvalidQualifierException;
import dev.frostlake.executor.OrderByExecutor;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.OuterFilters;
import dev.frostlake.executor.expressions.RowOrdinal;
import dev.frostlake.executor.expressions.RowOrdinalCell;
import dev.frostlake.executor.expressions.SqlTruth;
import dev.frostlake.executor.expressions.UnsupportedSubqueryException;
import dev.frostlake.executor.expressions.VariantComparisonCastException;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.ScannedRows;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * WHERE clause operator - filters rows based on a predicate expression.
 *
 * This operator supports three evaluation modes:
 * - SIMPLE: For single-table queries
 * - WITH_ALIASES: For multi-table JOINs with table aliases
 * - WITH_LATERAL_CONTEXT: For LATERAL joins with outer row context
 */
public class WhereOperator implements Operator {
    private static final Logger logger = LoggerFactory.getLogger(WhereOperator.class);

    // The rows this thread's filters have evaluated so far (see rowsEvaluated).
    private static final ThreadLocal<long[]> ROWS_EVALUATED = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    private final String whereExpression;
    private final WhereEvaluationMode mode;
    private boolean skipsChunks;

    public WhereOperator(final String whereExpression, final WhereEvaluationMode mode) {
        this.whereExpression = whereExpression;
        this.mode = mode;
    }

    /**
     * Lets the filter leave unread the chunks of a scan's rows whose statistics prove it FALSE for every row (see
     * {@link ChunkSkipping}): for a filter that reads one relation's rows as its scan handed them over and whose
     * rows are evaluated by the predicate alone.
     *
     * @return this operator
     */
    public WhereOperator skippingChunks() {
        this.skipsChunks = true;
        return this;
    }

    /**
     * How many rows the filters run by this thread have evaluated so far: every row a WHERE judged by its
     * predicate. A filter that skips a chunk of a scan's rows evaluates none of them.
     *
     * @return the count
     */
    public static long rowsEvaluated() {
        return ROWS_EVALUATED.get()[0];
    }

    /** Counts a row evaluated by a filter that is no such operator: a written table's (see {@link #rowsEvaluated}). */
    public static void noteEvaluated() {
        ROWS_EVALUATED.get()[0]++;
    }

    public WhereOperator(final String whereExpression) {
        this(whereExpression, WhereEvaluationMode.SIMPLE);
    }

    /**
     * Create a WHERE operator with automatic mode detection.
     */
    public static WhereOperator create(final String whereExpression, final OperatorContext context) {
        final WhereEvaluationMode mode;
        if (context.hasLateralContext()) {
            mode = WhereEvaluationMode.WITH_LATERAL_CONTEXT;
        } else if (context.hasMultipleTables()) {
            mode = WhereEvaluationMode.WITH_ALIASES;
        } else {
            mode = WhereEvaluationMode.SIMPLE;
        }
        return new WhereOperator(whereExpression, mode);
    }

    @Override
    public List<Row> execute(final List<Row> input, final OperatorContext context) {
        if (whereExpression == null || whereExpression.trim().isEmpty()) {
            return input;
        }

        logger.debug("Applying WHERE filter: {} (mode: {})", whereExpression, mode);

        switch (mode) {
            case WITH_LATERAL_CONTEXT:
                return filterWithLateralContext(input, context);
            case WITH_ALIASES:
                return filterWithAliases(input, context);
            case SIMPLE:
            default:
                return filterSimple(input, context);
        }
    }

    @Override
    public String getDescription() {
        return String.format(Locale.ROOT, "WHERE[%s, mode=%s]",
            whereExpression.length() > 50 ? whereExpression.substring(0, 47) + "..." : whereExpression,
            mode);
    }

    private Catalog getCatalog(final OperatorContext context) {
        if (context.getQueryExecutor() != null) {
            return context.getQueryExecutor().getCatalog();
        }
        return null;
    }

    /**
     * Simple filtering for single table queries.
     */
    private List<Row> filterSimple(final List<Row> rows, final OperatorContext context) {
        final ExpressionEvaluator evaluator = new ExpressionEvaluator(
            context.getTable(),
            context.getFunctionRegistry(),
            getCatalog(context),
            context.getQueryExecutor()
        );
        // Pass lateral context for nested correlated subqueries
        if (context.getLateralContext() != null) {
            evaluator.setOuterLateralContext(context.getLateralContext());
        }
        // Give the evaluator the FROM alias too (single table, so one entry): a correlated subquery in this
        // WHERE references the outer row by that alias (WHERE t.id = s.id), and the subquery's outer-row
        // context is assembled from the evaluator's alias map. Without it the context held only
        // TABLENAME.col keys, the alias-qualified reference missed, and the strip-qualifier fallback bound
        // it to the INNER table's same-named column — turning the correlation into t.id = t.id (always true).
        if (context.getAliasToTable() != null && !context.getAliasToTable().isEmpty()) {
            evaluator.setMultiTableContext(context.getAliasToTable(), context.getAllTables());
        }
        // Parse the predicate once, then evaluate the AST per row.
        final Expression parsed = evaluator.withNarrowingCastEqualitiesAnswered(
            ExpressionEvaluator.parse(whereExpression));
        evaluator.validatePredicate(parsed);
        final List<Row> filtered = new ArrayList<>();
        // The filter names its condition for the rows it reads; whatever runs inside a row's evaluation and names
        // another gives this one back before the row is done, so it is named once for them all.
        final RowOrdinalCell ordinals = RowOrdinal.cell();
        final ChunkSkipping skipping = !skipsChunks ? null : ChunkSkipping.over(parsed, rows,
            new RowExpressionEvaluator() {
                @Override
                public Object evaluate(final Expression expression, final Row row) {
                    return evaluator.evaluate(expression, row);
                }
            }, evaluator);
        final long[] evaluated = ROWS_EVALUATED.get();
        final long evaluatedBefore = evaluated[0];
        final Expression displacedFilter = OuterFilters.begin(parsed);
        try {
            for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
                if (skipping != null && rowIndex % ScannedRows.CHUNK_ROWS == 0
                        && skipping.skips(rowIndex / ScannedRows.CHUNK_ROWS)) {
                    // The rows keep their numbers: the next chunk's first row is numbered by its place in the scan.
                    rowIndex += ScannedRows.CHUNK_ROWS - 1;
                    continue;
                }
                final Row row = rows.get(rowIndex);
                evaluated[0]++;
                // Number the rows the filter reads, so a SEQ1/2/4/8 in the predicate counts them.
                final Long displacedOrdinal = ordinals.begin(rowIndex);
                try {
                    final Object result = evaluator.evaluate(parsed, row);
                    if (SqlTruth.isTrue(result)) {
                        filtered.add(row);
                    }
                } finally {
                    ordinals.end(displacedOrdinal);
                }
            }
        } finally {
            OuterFilters.end(displacedFilter);
        }

        if (skipping != null) {
            skipping.done(evaluated[0] - evaluatedBefore, filtered.size());
        }
        logger.debug("WHERE filter: {} -> {} rows", rows.size(), filtered.size());
        return filtered;
    }

    /**
     * Alias-aware filtering for multi-table queries with JOINs.
     * Falls back to simple evaluation if alias resolution fails.
     */
    /** The predicate, parsed, with the narrowing casts live answers without converting dropped. */
    private Expression narrowedPredicate(final OperatorContext context) {
        final ExpressionEvaluator evaluator = new ExpressionEvaluator(
            context.getTable(),
            context.getFunctionRegistry(),
            getCatalog(context),
            context.getQueryExecutor()
        );
        if (context.getAliasToTable() != null && !context.getAliasToTable().isEmpty()) {
            evaluator.setMultiTableContext(context.getAliasToTable(), context.getAllTables());
        }
        return evaluator.withNarrowingCastEqualitiesAnswered(ExpressionEvaluator.parse(whereExpression));
    }

    /** One-shot predicate-type validation (Snowflake rejects a condition whose static type is no BOOLEAN). */
    private void validatePredicateOnce(final Expression parsed, final OperatorContext context) {
        final ExpressionEvaluator typeChecker = new ExpressionEvaluator(
            context.getTable(),
            context.getFunctionRegistry(),
            getCatalog(context),
            context.getQueryExecutor()
        );
        if (context.getAliasToTable() != null && !context.getAliasToTable().isEmpty()) {
            typeChecker.setMultiTableContext(context.getAliasToTable(), context.getAllTables());
        }
        typeChecker.validatePredicate(parsed);
    }

    private List<Row> filterWithAliases(final List<Row> rows, final OperatorContext context) {
        final List<Row> filtered = new ArrayList<>();
        final Expression parsed = narrowedPredicate(context);
        validatePredicateOnce(parsed, context);
        final RowOrdinalCell ordinals = RowOrdinal.cell();
        // Only a chunk holding one value of the key is judged here: by this filter's own evaluation of its row.
        final ChunkSkipping skipping = !skipsChunks ? null : ChunkSkipping.over(parsed, rows,
            new RowExpressionEvaluator() {
                @Override
                public Object evaluate(final Expression expression, final Row row) {
                    return evaluateWithAliases(expression, row, context);
                }
            }, null);
        final long[] evaluated = ROWS_EVALUATED.get();
        final long evaluatedBefore = evaluated[0];

        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            if (skipping != null && rowIndex % ScannedRows.CHUNK_ROWS == 0
                    && skipping.skips(rowIndex / ScannedRows.CHUNK_ROWS)) {
                rowIndex += ScannedRows.CHUNK_ROWS - 1;
                continue;
            }
            final Row row = rows.get(rowIndex);
            evaluated[0]++;
            final Long displacedOrdinal = ordinals.begin(rowIndex);
            final Expression displacedFilter = OuterFilters.begin(parsed);
            try {
                // Try to evaluate with alias support
                final Object result = evaluateWithAliases(parsed, row, context);
                if (SqlTruth.isTrue(result)) {
                    filtered.add(row);
                }
            } catch (final AmbiguousColumnException ambiguous) {
                // Definitive — live compiles this to "ambiguous column name": no lenient retry.
                throw ambiguous;
            } catch (final InvalidQualifierException invalidQualifier) {
                // Also definitive — an alias REPLACES the table name; the keyless fallback below
                // would quietly resolve what live rejects.
                throw invalidQualifier;
            } catch (final VariantComparisonCastException castFailure) {
                // Definitive too: the keyless fallback cannot type the VARIANT, so it would read the pair
                // as unequal where the comparison fails (live-verified).
                throw castFailure;
            } catch (final UnsupportedSubqueryException unsupported) {
                // Definitive too: a correlated subquery live cannot evaluate over the joined row. The keyless
                // fallback reads the row without its relations, where the refused shape is no longer seen.
                throw unsupported;
            } catch (final Exception e) {
                // A name the relations' own reading does not reach is looked for in the row alone; what the row's
                // values raise, a division by zero or a failed conversion, is the statement's refusal, and so is its
                // cancel or its timeout.
                if (e instanceof RuntimeException && !OrderByExecutor.reachesNoColumn((RuntimeException) e)
                        && !SqlCompilationError.isCompilationError(e.getMessage())) {
                    throw (RuntimeException) e;
                }
                logger.warn("Failed to evaluate WHERE clause with aliases: {}, trying simple evaluation",
                    e.getMessage());
                // Fallback to simple evaluation
                try {
                    final ExpressionEvaluator evaluator = new ExpressionEvaluator(
                        context.getTable(),
                        context.getFunctionRegistry(),
                        getCatalog(context),
                        context.getQueryExecutor()
                    );
                    final Object result = evaluator.evaluate(parsed, row);
                    if (SqlTruth.isTrue(result)) {
                        filtered.add(row);
                    }
                } catch (final RuntimeException e2) {
                    // Neither evaluation computes the predicate for this row: the statement is refused, as live
                    // refuses a value it cannot convert, rather than the row being dropped.
                    throw e instanceof RuntimeException ? (RuntimeException) e : e2;
                }
            } finally {
                ordinals.end(displacedOrdinal);
                OuterFilters.end(displacedFilter);
            }
        }

        if (skipping != null) {
            skipping.done(evaluated[0] - evaluatedBefore, filtered.size());
        }
        logger.debug("WHERE filter (with aliases): {} -> {} rows", rows.size(), filtered.size());
        return filtered;
    }

    /**
     * Lateral context filtering for LATERAL joins.
     * Falls back to alias-aware evaluation if lateral context is not available.
     */
    private List<Row> filterWithLateralContext(final List<Row> rows, final OperatorContext context) {
        if (!context.hasLateralContext()) {
            logger.warn("Lateral context not available, falling back to alias-aware evaluation");
            return filterWithAliases(rows, context);
        }

        final List<Row> filtered = new ArrayList<>();
        final Expression parsed = narrowedPredicate(context);
        validatePredicateOnce(parsed, context);
        final RowOrdinalCell ordinals = RowOrdinal.cell();
        final long[] evaluated = ROWS_EVALUATED.get();

        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            final Row row = rows.get(rowIndex);
            evaluated[0]++;
            final Long displacedOrdinal = ordinals.begin(rowIndex);
            final Expression displacedFilter = OuterFilters.begin(parsed);
            try {
                // For lateral context, we need to evaluate with outer row values
                // This is a placeholder - full implementation would require QueryExecutor integration
                final Object result = evaluateWithAliases(parsed, row, context);
                if (SqlTruth.isTrue(result)) {
                    filtered.add(row);
                }
            } catch (final AmbiguousColumnException ambiguous) {
                throw ambiguous;
            } catch (final InvalidQualifierException invalidQualifier) {
                throw invalidQualifier;
            } finally {
                ordinals.end(displacedOrdinal);
                OuterFilters.end(displacedFilter);
            }
        }

        logger.debug("WHERE filter (with lateral): {} -> {} rows", rows.size(), filtered.size());
        return filtered;
    }

    /**
     * Evaluate expression with alias and multi-table support.
     * Uses custom expression evaluator from context if available, otherwise falls back to simple evaluation.
     */
    private Object evaluateWithAliases(final Expression expr, final Row row, final OperatorContext context) {
        // Use custom expression evaluator if available (for JOIN queries)
        if (context.hasCustomExpressionEvaluator()) {
            return context.getExpressionEvaluator().evaluate(expr, row);
        }

        // Fallback to simple evaluation
        final ExpressionEvaluator evaluator = new ExpressionEvaluator(
            context.getTable(),
            context.getFunctionRegistry(),
            getCatalog(context)
        );
        return evaluator.evaluate(expr, row);
    }
}
