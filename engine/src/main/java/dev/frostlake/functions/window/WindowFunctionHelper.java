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

package dev.frostlake.functions.window;

import dev.frostlake.executor.ValueComparisons;
import dev.frostlake.executor.expressions.CollationSpec;
import dev.frostlake.functions.aggregate.AggregateNumerics;
import dev.frostlake.types.DecimalText;
import dev.frostlake.values.ApproximateText;
import dev.frostlake.values.ApproximateValues;
import dev.frostlake.values.Decfloats;

import java.math.BigDecimal;
import java.util.List;

/**
 * Shared logic for Snowflake window functions.
 * All methods work on pre-sorted partition row lists.
 */
public final class WindowFunctionHelper {

    private WindowFunctionHelper() {}

    /**
     * NTILE(n) — divides the sorted partition into n buckets and answers the 1-based bucket of the row at
     * {@code position}. Buckets differ in size by at most one, the larger ones first.
     *
     * @param size the partition's row count
     * @param position the row's 0-based position in the sorted partition, or -1 when unknown
     * @param buckets the requested bucket count
     * @return the row's bucket
     */
    public static long ntile(final int size, final int position, final int buckets) {
        if (size == 0 || buckets <= 0 || position < 0) return 1L;
        // Bucket size: larger buckets come first when not evenly divisible
        final int largeSize = (int) Math.ceil((double) size / buckets);
        int largeCount = size % buckets == 0 ? 0 : size % buckets;  // how many "large" buckets
        if (largeCount == 0) largeCount = buckets;                   // all same size
        final int splitPoint = largeCount * largeSize;
        if (position < splitPoint) {
            return (long) (position / largeSize + 1);
        } else {
            final int smallSize = size / buckets;
            return (long) (largeCount + (position - splitPoint) / smallSize + 1);
        }
    }

    /**
     * RATIO_TO_REPORT(expr) — value / SUM(value over partition). A text is read as the number it spells,
     * and one that spells none fails the query as the sum it is divided by would: "Numeric value 'a' is
     * not recognized" (live-verified).
     */
    public static Object ratioToReport(final Object currentValue, final List<Object> allValues) {
        if (currentValue == null) return null;
        final double cur = ratioNumber(currentValue);
        return ratioOfTotal(cur, ratioTotal(allValues));
    }

    /**
     * The sum a RATIO_TO_REPORT share divides by: every non-NULL value of the partition read as
     * {@link #ratioNumber} reads it, added in partition order as doubles.
     *
     * @param allValues every value of the partition, in its order
     * @return the sum, zero when the partition holds no value
     */
    public static double ratioTotal(final List<Object> allValues) {
        double sum = 0;
        for (final Object v : allValues) {
            if (v != null) sum += ratioNumber(v);
        }
        return sum;
    }

    /**
     * One row's share of a partition total, or NULL when the total is zero.
     *
     * @param current the row's value, read by {@link #ratioNumber}
     * @param total the partition's {@link #ratioTotal}
     * @return the share, or null
     */
    public static Object ratioOfTotal(final double current, final double total) {
        return total == 0 ? null : current / total;
    }

    /**
     * RATIO_TO_REPORT over DECFLOAT values: the current value divided by the partition's sum as DECFLOAT divides, the
     * sum added up as DECFLOAT adds, each step to thirty-eight digits - so a share of 1e-50 beside 1 is 1e-50; NULL for
     * a NULL value or a sum of zero (live-verified).
     *
     * @param currentValue the current row's value
     * @param allValues    every value of the partition
     * @return the share, or null
     */
    public static Object decfloatRatioToReport(final Object currentValue, final List<Object> allValues) {
        if (!(currentValue instanceof Number)) {
            return null;
        }
        return decfloatRatioOfTotal(currentValue, decfloatRatioTotal(allValues));
    }

    /**
     * The DECFLOAT sum a RATIO_TO_REPORT share divides by, added in partition order as DECFLOAT adds.
     *
     * @param allValues every value of the partition, in its order
     * @return the sum, or null when the partition holds no number
     */
    public static BigDecimal decfloatRatioTotal(final List<Object> allValues) {
        BigDecimal sum = null;
        for (final Object v : allValues) {
            if (v instanceof Number) {
                final BigDecimal held = Decfloats.of((Number) v, "RATIO_TO_REPORT");
                sum = sum == null ? held : Decfloats.add(sum, held);
            }
        }
        return sum;
    }

    /**
     * One row's DECFLOAT share of a partition total.
     *
     * @param currentValue the row's value, a number
     * @param total the partition's {@link #decfloatRatioTotal}, or null
     * @return the share, or null when the total is null or zero
     */
    public static Object decfloatRatioOfTotal(final Object currentValue, final BigDecimal total) {
        if (total == null || total.signum() == 0) {
            return null;
        }
        return Decfloats.divide(Decfloats.of((Number) currentValue, "RATIO_TO_REPORT"), total);
    }

    /**
     * A non-NULL RATIO_TO_REPORT value as the double it is summed and divided as; a text that spells no number
     * fails.
     *
     * @param v the value
     * @return its double
     */
    public static double ratioNumber(final Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            // A text reads as a cast to FLOAT reads it, a hexadecimal number included: RATIO_TO_REPORT('0x10')
            // is 1.0, and a finite text past the double's range is no number (both live-verified).
            if (ApproximateText.overflows((String) v)) {
                throw new RuntimeException(ApproximateText.unreadable((String) v));
            }
            return ApproximateValues.written(v).doubleValue();
        }
        try {
            return DecimalText.parse(v.toString().trim()).doubleValue();
        } catch (final NumberFormatException noNumber) {
            if (v instanceof String) {
                throw new RuntimeException("Numeric value '" + v + "' is not recognized");
            }
            return toDouble(v);
        }
    }

    /**
     * FIRST_VALUE(expr) — value of expr in the first row of the window frame. With RESPECT NULLS
     * (Snowflake's default) the first row's value is returned even if it is NULL; with IGNORE NULLS
     * the first non-null value is returned (null if the frame has none).
     */
    public static Object firstValue(final List<Object> frameValues, final boolean ignoreNulls) {
        if (frameValues.isEmpty()) {
            return null;
        }
        if (!ignoreNulls) {
            return frameValues.get(0);
        }
        for (final Object v : frameValues) {
            if (v != null) return v;
        }
        return null;
    }

    /**
     * LAST_VALUE(expr) — value of expr in the last row of the window frame. RESPECT NULLS (default)
     * returns the last row's value even if NULL; IGNORE NULLS returns the last non-null value.
     */
    public static Object lastValue(final List<Object> frameValues, final boolean ignoreNulls) {
        if (frameValues.isEmpty()) {
            return null;
        }
        if (!ignoreNulls) {
            return frameValues.get(frameValues.size() - 1);
        }
        for (int i = frameValues.size() - 1; i >= 0; i--) {
            if (frameValues.get(i) != null) return frameValues.get(i);
        }
        return null;
    }

    /**
     * NTH_VALUE(expr, n) — value of expr in the nth row of the partition (1-based).
     */
    public static Object nthValue(final List<Object> frameValues, final int n) {
        if (n <= 0 || n > frameValues.size()) return null;
        return frameValues.get(n - 1);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /**
     * Two values that are not NULL as a frame's MIN and MAX order them, which is as the grouped aggregates do: a text
     * under its argument's collation, a VARIANT in the VARIANT order, a zoned timestamp by its moment, an interval by
     * its span, and {@code -0.0} tied with {@code 0.0}, so that the first of the two seen is kept.
     *
     * @param a     one value
     * @param b     the other
     * @param rules the collation of the argument, or null for none
     * @return negative, zero (a tie) or positive
     */
    public static int compareValues(final Object a, final Object b, final CollationSpec rules) {
        if (rules != null && a instanceof String && b instanceof String) {
            return rules.compare((String) a, (String) b);
        }
        return ValueComparisons.compareForExtreme(a, b);
    }

    public static double toDouble(final Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try {
            return Double.parseDouble(v.toString());
        } catch (final Exception e) {
            return 0;
        }
    }

    // ── window aggregates (SUM/AVG/MIN/MAX over a frame, nulls ignored) ──────────

    /** SUM over the frame, ignoring nulls; null when the frame has no non-null values (SQL SUM semantics). */
    public static Object sum(final List<Object> values) {
        // SUM preserves integer-ness: a window SUM over INT / NUMBER(p,0) values is a whole number, not X.0
        // (empty / all-null -> NULL). Decimal / float inputs keep the prior double result.
        return AggregateNumerics.sum(values);
    }

    /** The declared-VARIANT-argument flavour — live, {@code SUM(v:b) OVER ()} is DOUBLE
     * (SYSTEM$TYPEOF FLOAT) exactly like the grouped form, even over whole-number JSON values. */
    public static Object sum(final List<Object> values, final boolean variantArgument) {
        return AggregateNumerics.sum(values, variantArgument);
    }

    /** AVG over the frame, ignoring nulls; null when there are no non-null values. Shares the grouped
     * AVG's Snowflake typing: fixed-point inputs average to a scale-(max input scale + 6) BigDecimal,
     * any double/VARIANT input keeps the double average. */
    public static Object avg(final List<Object> values) {
        return AggregateNumerics.avg(values);
    }

    /** See {@link #sum(List, boolean)} — the same declared-VARIANT rule applied to a window AVG. */
    public static Object avg(final List<Object> values, final boolean variantArgument) {
        return AggregateNumerics.avg(values, variantArgument);
    }

    /**
     * AVG over a NON-CUMULATIVE window, which declares three decimals wider than its input rather than
     * six and TRUNCATES to that scale — see
     * {@link AggregateNumerics#nonCumulativeWindowAvg(Iterable, boolean)}.
     */
    public static Object nonCumulativeAvg(final List<Object> values, final boolean variantArgument) {
        return AggregateNumerics.nonCumulativeWindowAvg(values, variantArgument);
    }

    /**
     * SUM over a window frame given as the partials its FLOAT sum is read in — see
     * {@link AggregateNumerics#windowSum(List, boolean, boolean)}.
     */
    public static Object sum(final List<List<Object>> partials, final boolean variantArgument,
                             final boolean rowWise) {
        return AggregateNumerics.windowSum(partials, variantArgument, rowWise);
    }

    /**
     * AVG over a window frame given as the partials its FLOAT sum is read in, at a cumulative window's
     * scale or a non-cumulative one's — see {@link AggregateNumerics#windowAvg(List, boolean, boolean, boolean)}.
     */
    public static Object avg(final List<List<Object>> partials, final boolean variantArgument,
                             final boolean nonCumulative, final boolean rowWise) {
        return AggregateNumerics.windowAvg(partials, variantArgument, nonCumulative, rowWise);
    }

    /** MIN over the frame (by {@link #compareValues}), ignoring nulls; preserves the element's type. */
    public static Object min(final List<Object> values, final CollationSpec rules) {
        Object best = null;
        for (final Object v : values) {
            if (v != null && (best == null || compareValues(v, best, rules) < 0)) best = v;
        }
        return best;
    }

    /** MAX over the frame (by {@link #compareValues}), ignoring nulls; preserves the element's type. */
    public static Object max(final List<Object> values, final CollationSpec rules) {
        Object best = null;
        for (final Object v : values) {
            if (v != null && (best == null || compareValues(v, best, rules) > 0)) best = v;
        }
        return best;
    }
}
