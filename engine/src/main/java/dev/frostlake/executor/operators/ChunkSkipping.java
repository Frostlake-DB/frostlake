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

import dev.frostlake.executor.ExpressionEvaluator;
import dev.frostlake.executor.expressions.BetweenExpression;
import dev.frostlake.executor.expressions.BinaryOperationExpression;
import dev.frostlake.executor.expressions.BinaryOperator;
import dev.frostlake.executor.expressions.CastExpression;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.InExpression;
import dev.frostlake.executor.expressions.IntervalExpression;
import dev.frostlake.executor.expressions.IsNullExpression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.executor.expressions.OuterFilters;
import dev.frostlake.executor.expressions.RowOrdinal;
import dev.frostlake.executor.expressions.UnaryOperationExpression;
import dev.frostlake.executor.expressions.UnaryOperator;
import dev.frostlake.storage.ChunkBounds;
import dev.frostlake.storage.ChunkBoundsDraft;
import dev.frostlake.storage.ChunkDescribed;
import dev.frostlake.storage.ChunkValueKind;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.ScannedRows;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Tells a WHERE over a scan's rows which chunks of them it need not read: those whose statistics of a clustering
 * key prove that the filter answers FALSE for every row (see {@link ScannedRows}, {@link ChunkBounds}). The rows of
 * every other chunk are evaluated one by one as they always were, so the statistics can only save work.
 *
 * <p><b>Which rows are left unevaluated.</b> An AND answers FALSE as soon as its left operand is FALSE and
 * evaluates nothing after it, so a row whose first conjunct is FALSE is answered by that conjunct alone. The
 * conjuncts judged are therefore the leading ones, in the order the row would evaluate them, and only those that
 * read one column of the relation and constants ({@link KeyConjunct}); one that stands behind others is judged too
 * where none of those can fault for any row - a column of BOOLEANs, a NULL test of a column, a comparison of columns
 * and constants of one kind -, for the AND is FALSE then whatever they answer. For a chunk, each is judged in turn: FALSE
 * for every row - the chunk is skipped; holding for some row but evaluated without a fault for each - the next is
 * judged; anything else - the chunk is read. A row skipped is a row the filter would have answered FALSE having
 * evaluated nothing but those comparisons.
 *
 * <p><b>How a conjunct is judged for a chunk.</b>
 * <ul>
 *   <li>The column holds one value over the chunk: the filter's own evaluator answers the conjunct for the chunk's
 *       first row, and that is the answer for every row, whatever the comparison does with the value - a
 *       collation, a conversion, a VARIANT.</li>
 *   <li>The column holds several values, all texts, all exact numbers, all dates or all timestamps with no zone and
 *       none NULL, and the conjunct is {@code =}, {@code <}, {@code <=}, {@code >} or {@code >=} against a literal of
 *       that kind or a constant made of literals by casts, signs and sums, ordered plainly
 *       (see {@link ExpressionEvaluator#plainOrderOf}): by the chunk's least and greatest value.</li>
 * </ul>
 * Which column a name reads is asked of the evaluator too: it reads the name over a row of marks, one for each
 * position.
 */
public final class ChunkSkipping {

    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkSkipping.class);

    // What this thread's filters did with the chunks of the scans they read: read, skipped.
    private static final ThreadLocal<long[]> CHUNKS = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[2];
        }
    };

    private final List<Row> rows;
    private final ChunkDescribed scan;
    private final Expression predicate;
    private final RowExpressionEvaluator evaluator;
    private final List<KeyConjunct> conjuncts;
    private int read;
    private int skipped;

    private ChunkSkipping(final List<Row> rows, final Expression predicate, final RowExpressionEvaluator evaluator,
                          final List<KeyConjunct> conjuncts) {
        this.rows = rows;
        this.scan = (ChunkDescribed) rows;
        this.predicate = predicate;
        this.evaluator = evaluator;
        this.conjuncts = conjuncts;
    }

    /**
     * How many chunks of scanned rows the filters run by this thread have read so far, of the scans whose rows
     * knew their chunks' statistics and whose filter opened with a conjunct on a clustering key.
     *
     * @return the count
     */
    public static long chunksRead() {
        return CHUNKS.get()[0];
    }

    /**
     * How many chunks of scanned rows the filters run by this thread have skipped so far.
     *
     * @return the count
     */
    public static long chunksSkipped() {
        return CHUNKS.get()[1];
    }

    /**
     * What may skip chunks for a filter over rows, if anything may.
     *
     * @param predicate the filter, as the rows are evaluated against it
     * @param input     the rows the filter reads
     * @param evaluator what evaluates the filter, and so each part of it, for a row
     * @param typer     what tells how a comparison orders its operands, or null where only a chunk of one value
     *                  is judged
     * @return the judge, or null where the rows know no statistics or the filter opens with no conjunct on a
     *         column statistics are kept of
     */
    public static ChunkSkipping over(final Expression predicate, final List<Row> input,
                              final RowExpressionEvaluator evaluator, final ExpressionEvaluator typer) {
        if (!(input instanceof ChunkDescribed) || input.isEmpty()) {
            return null;
        }
        final List<Row> rows = input;
        final ChunkDescribed scan = (ChunkDescribed) input;
        final List<Expression> leaves = new ArrayList<Expression>();
        collect(predicate, leaves);
        final List<KeyConjunct> leading = new ArrayList<KeyConjunct>();
        Row marks = null;
        for (final Expression leaf : leaves) {
            if (marks == null) {
                marks = marks(rows.get(0).size());
            }
            final KeyConjunct conjunct = read(leaf, typer, evaluator, marks);
            if (conjunct != null) {
                conjunct.column = columnRead(conjunct.reference, marks, evaluator);
                if (conjunct.column >= 0 && scan.describes(conjunct.column)) {
                    leading.add(conjunct);
                    continue;
                }
            }
            if (!neverFaults(leaf, typer, evaluator, marks)) {
                break;
            }
        }
        return leading.isEmpty() ? null : new ChunkSkipping(rows, predicate, evaluator, leading);
    }

    /**
     * The column a filter's first conjunct compares with literals, where it is such a conjunct: what tells a
     * source that keeps its rows grouped by a clustering key that the filter is one on the key.
     *
     * @param predicate the filter
     * @return the column's name as written, or null for a filter that opens otherwise
     */
    public static String leadingColumn(final Expression predicate) {
        final List<Expression> leaves = new ArrayList<Expression>();
        collect(predicate, leaves);
        final KeyConjunct first = leaves.isEmpty() ? null : read(leaves.get(0), null, null, null);
        return first == null || first.reference.isQualified() ? null : first.reference.getColumnName();
    }

    /**
     * Whether the filter answers FALSE for every row of a chunk, by the chunk's statistics.
     *
     * @param chunk the chunk's number
     * @return whether the chunk's rows need not be read
     */
    public boolean skips(final int chunk) {
        final boolean proven = provenFalse(chunk);
        CHUNKS.get()[proven ? 1 : 0]++;
        if (proven) {
            skipped++;
        } else {
            read++;
        }
        return proven;
    }

    /**
     * Tells the log what the filter read, once it has read it.
     *
     * @param evaluated how many rows the filter evaluated
     * @param kept      how many it kept
     */
    public void done(final long evaluated, final int kept) {
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("filter on a clustering key: chunks read {} of {}, rows evaluated {} of {}, kept {}",
                Integer.valueOf(read), Integer.valueOf(read + skipped), Long.valueOf(evaluated),
                Integer.valueOf(rows.size()), Integer.valueOf(kept));
        }
    }

    private boolean provenFalse(final int chunk) {
        for (final KeyConjunct conjunct : conjuncts) {
            final ChunkBounds bounds = scan.bounds(chunk, conjunct.column);
            final ChunkVerdict verdict = bounds == null ? ChunkVerdict.UNKNOWN : judge(conjunct, bounds, chunk);
            if (verdict == ChunkVerdict.FALSE_FOR_ALL) {
                return true;
            }
            if (verdict != ChunkVerdict.HARMLESS) {
                return false;
            }
        }
        return false;
    }

    private ChunkVerdict judge(final KeyConjunct conjunct, final ChunkBounds bounds, final int chunk) {
        if (bounds.isOneValue()) {
            return judgeByFirstRow(conjunct, bounds, chunk);
        }
        if (conjunct.ordering == null || bounds.kind() != conjunct.kind || bounds.least() == null) {
            return ChunkVerdict.UNKNOWN;
        }
        // A plain comparison faults for no value, and is NULL for a NULL.
        if (bounds.holdsNull()) {
            return ChunkVerdict.HARMLESS;
        }
        final int least = ChunkBounds.order(conjunct.kind, bounds.least(), conjunct.literal);
        final int greatest = ChunkBounds.order(conjunct.kind, bounds.greatest(), conjunct.literal);
        final boolean never;
        switch (conjunct.ordering) {
            case EQUAL:
                never = least > 0 || greatest < 0;
                break;
            case LESS_THAN:
                never = least >= 0;
                break;
            case LESS_THAN_OR_EQUAL:
                never = least > 0;
                break;
            case GREATER_THAN:
                never = greatest <= 0;
                break;
            case GREATER_THAN_OR_EQUAL:
                never = greatest < 0;
                break;
            default:
                return ChunkVerdict.UNKNOWN;
        }
        return never ? ChunkVerdict.FALSE_FOR_ALL : ChunkVerdict.HARMLESS;
    }

    /** A chunk whose column holds one value: the conjunct's answer for its first row is its answer for each. */
    private ChunkVerdict judgeByFirstRow(final KeyConjunct conjunct, final ChunkBounds bounds, final int chunk) {
        final int at = chunk * ScannedRows.CHUNK_ROWS;
        final Row row = rows.get(at);
        final Object stored = conjunct.column < row.size() ? row.getValue(conjunct.column) : null;
        // The row is the chunk's own: its value is the one the statistics were drawn from.
        if (bounds.least() == null ? stored != null
                : stored == null || !ChunkBoundsDraft.sameValue(bounds.least(), stored)) {
            return ChunkVerdict.UNKNOWN;
        }
        final Long displacedOrdinal = RowOrdinal.begin(at);
        final Expression displacedFilter = OuterFilters.begin(predicate);
        try {
            final Object answer = evaluator.evaluate(conjunct.conjunct, row);
            if (Boolean.FALSE.equals(answer)) {
                return ChunkVerdict.FALSE_FOR_ALL;
            }
            return answer == null || Boolean.TRUE.equals(answer) ? ChunkVerdict.HARMLESS : ChunkVerdict.UNKNOWN;
        } catch (final RuntimeException faulted) {
            // The rows are read, and the first of them raises what the conjunct raises.
            return ChunkVerdict.UNKNOWN;
        } finally {
            RowOrdinal.end(displacedOrdinal);
            OuterFilters.end(displacedFilter);
        }
    }

    /** The conjuncts of a condition in the order a row evaluates them: what its ANDs join, left before right. */
    private static void collect(final Expression condition, final List<Expression> into) {
        if (condition instanceof BinaryOperationExpression
                && ((BinaryOperationExpression) condition).getOperator() == BinaryOperator.AND) {
            collect(((BinaryOperationExpression) condition).getLeft(), into);
            collect(((BinaryOperationExpression) condition).getRight(), into);
            return;
        }
        into.add(condition);
    }

    /** Whether a conjunct on no key answers for every row without a fault (see {@link ExpressionEvaluator#neverFaults}). */
    private static boolean neverFaults(final Expression leaf, final ExpressionEvaluator typer,
                                       final RowExpressionEvaluator evaluator, final Row marks) {
        if (leaf instanceof IsNullExpression) {
            return isColumn(((IsNullExpression) leaf).getOperand());
        }
        if (typer == null) {
            return false;
        }
        if (isColumn(leaf)) {
            return typer.neverFaults(leaf);
        }
        if (!(leaf instanceof BinaryOperationExpression)) {
            return false;
        }
        final BinaryOperationExpression comparison = (BinaryOperationExpression) leaf;
        return readsPlainly(comparison.getLeft(), evaluator, marks) && readsPlainly(comparison.getRight(), evaluator, marks)
            && typer.neverFaults(comparison);
    }

    private static boolean readsPlainly(final Expression operand, final RowExpressionEvaluator evaluator,
                                        final Row marks) {
        return isColumn(operand) || operand instanceof LiteralExpression
            || isConstant(operand) && valueOf(operand, evaluator, marks) != null;
    }

    /** Whether an operand is made of literals by casts, signs, additions and subtractions alone. */
    private static boolean isConstant(final Expression operand) {
        if (operand instanceof CastExpression) {
            return isConstant(((CastExpression) operand).getExpression());
        }
        if (operand instanceof UnaryOperationExpression) {
            final UnaryOperationExpression signed = (UnaryOperationExpression) operand;
            return (signed.getOperator() == UnaryOperator.NEGATE || signed.getOperator() == UnaryOperator.PLUS)
                && isConstant(signed.getOperand());
        }
        if (operand instanceof BinaryOperationExpression) {
            final BinaryOperationExpression shifted = (BinaryOperationExpression) operand;
            return (shifted.getOperator() == BinaryOperator.ADD || shifted.getOperator() == BinaryOperator.SUBTRACT)
                && isConstant(shifted.getLeft()) && isConstant(shifted.getRight());
        }
        return operand instanceof LiteralExpression || operand instanceof IntervalExpression;
    }

    /** A constant's value, or null where it is NULL or cannot be computed. */
    private static Object valueOf(final Expression constant, final RowExpressionEvaluator evaluator, final Row marks) {
        try {
            return evaluator.evaluate(constant, marks);
        } catch (final RuntimeException faulted) {
            // The rows are read, and the first that reaches it raises it.
            return null;
        }
    }

    /** A conjunct that reads one column and constants, or null for any other. */
    private static KeyConjunct read(final Expression leaf, final ExpressionEvaluator typer,
                                    final RowExpressionEvaluator evaluator, final Row marks) {
        if (leaf instanceof InExpression) {
            final InExpression list = (InExpression) leaf;
            if (list.hasSubquery() || list.getValues() == null || !isColumn(list.getValue())) {
                return null;
            }
            for (final Expression member : list.getValues()) {
                if (!(member instanceof LiteralExpression)) {
                    return null;
                }
            }
            return new KeyConjunct(leaf, (ColumnReferenceExpression) list.getValue());
        }
        if (leaf instanceof BetweenExpression) {
            final BetweenExpression range = (BetweenExpression) leaf;
            return isColumn(range.getValue()) && range.getLower() instanceof LiteralExpression
                && range.getUpper() instanceof LiteralExpression
                ? new KeyConjunct(leaf, (ColumnReferenceExpression) range.getValue()) : null;
        }
        if (!(leaf instanceof BinaryOperationExpression)) {
            return null;
        }
        final BinaryOperationExpression comparison = (BinaryOperationExpression) leaf;
        final BinaryOperator written = comparison.getOperator();
        final BinaryOperator mirrored = mirrored(written);
        if (mirrored == null && written != BinaryOperator.NOT_EQUAL) {
            return null;
        }
        final boolean columnLeft = isColumn(comparison.getLeft()) && isRead(comparison.getRight(), typer);
        final boolean columnRight = isColumn(comparison.getRight()) && isRead(comparison.getLeft(), typer);
        if (!columnLeft && !columnRight) {
            return null;
        }
        final KeyConjunct conjunct = new KeyConjunct(leaf,
            (ColumnReferenceExpression) (columnLeft ? comparison.getLeft() : comparison.getRight()));
        final Expression other = columnLeft ? comparison.getRight() : comparison.getLeft();
        if (typer != null && mirrored != null) {
            final ChunkValueKind kind = typer.plainOrderOf(comparison);
            final Object literal = kind == null ? null
                : other.getClass() == LiteralExpression.class ? ((LiteralExpression) other).getValue()
                : valueOf(other, evaluator, marks);
            if (kind != null && literal != null && ChunkBounds.kindOf(literal) == kind) {
                conjunct.ordering = columnLeft ? written : mirrored;
                conjunct.kind = kind;
                conjunct.literal = literal;
            }
        }
        return conjunct;
    }

    /** Whether a comparison's other operand is one a chunk of one value is judged beside: a literal, or a constant. */
    private static boolean isRead(final Expression operand, final ExpressionEvaluator typer) {
        return operand instanceof LiteralExpression || typer != null && isConstant(operand);
    }

    /** The comparison that holds of (b, a) where the given one holds of (a, b); null for no ordering comparison. */
    private static BinaryOperator mirrored(final BinaryOperator comparison) {
        switch (comparison) {
            case EQUAL:
                return BinaryOperator.EQUAL;
            case LESS_THAN:
                return BinaryOperator.GREATER_THAN;
            case LESS_THAN_OR_EQUAL:
                return BinaryOperator.GREATER_THAN_OR_EQUAL;
            case GREATER_THAN:
                return BinaryOperator.LESS_THAN;
            case GREATER_THAN_OR_EQUAL:
                return BinaryOperator.LESS_THAN_OR_EQUAL;
            default:
                return null;
        }
    }

    /** Whether an operand is a column's bare name: no positional reference, no hierarchy operator over it. */
    static boolean isColumn(final Expression operand) {
        if (operand == null || operand.getClass() != ColumnReferenceExpression.class) {
            return false;
        }
        final ColumnReferenceExpression reference = (ColumnReferenceExpression) operand;
        return reference.getPositionalOrdinal() <= 0 && reference.getColumnName() != null
            && !reference.getColumnName().startsWith("$") && reference.getStarArgument() == null;
    }

    /** A row of the relation's width holding a mark of its own at each position. */
    static Row marks(final int width) {
        final List<Object> values = new ArrayList<Object>(width);
        for (int i = 0; i < width; i++) {
            values.add(new String("mark"));
        }
        return Row.of(values);
    }

    /**
     * The position a column reference reads, as the filter's evaluator resolves the name: it is handed a row of
     * marks and answers the mark of the position it read.
     *
     * @return the position, or -1 where the name reads no one position of the row
     */
    private static int columnRead(final ColumnReferenceExpression reference, final Row marks,
                                  final RowExpressionEvaluator evaluator) {
        final Object read;
        try {
            read = evaluator.evaluate(reference, marks);
        } catch (final RuntimeException unresolved) {
            return -1;
        }
        return positionOf(read, marks);
    }

    /** Which of the marks a value is, or -1 where it is none. */
    static int positionOf(final Object read, final Row marks) {
        for (int i = 0; i < marks.size(); i++) {
            if (marks.getValue(i) == read) {
                return i;
            }
        }
        return -1;
    }
}
