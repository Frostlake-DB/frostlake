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

import dev.frostlake.executor.SessionInputFormats;
import dev.frostlake.executor.SessionTimestampMapping;
import dev.frostlake.executor.SessionZone;
import dev.frostlake.types.DateTimeType;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;

/**
 * A cast of a text constant to a date, a time or a timestamp is converted once for the rows an evaluator reads,
 * not once for each: {@code WHERE at >= CAST('2026-06-01 00:00:00.000' AS TIMESTAMP_NTZ) - INTERVAL '7 DAY'}
 * reads its text for the first row that reaches the cast and hands the later rows the value it read. As
 * {@link ConstantArithmeticFold} keeps its trees, the value is kept by the cast's node for the life of the
 * evaluator's visitor, never on the node itself, which a cached parse shares between statements and sessions.
 *
 * <p>Folded is a cast, not a TRY_CAST, whose operand is a text literal and whose target is a DATE, a TIME or a
 * timestamp, read by AUTO detection. What that conversion reads beside the text is the session's zone and the
 * flavour a bare TIMESTAMP means; a value is handed out only while both stand as they did when it was converted,
 * and nothing is folded while the session, or a load, sets a date, time or timestamp input format.
 *
 * <p>The value is kept only once the cast has been carried out in full for a row, so a text that cannot be read is
 * refused when a row reaches the cast and each time one does, as before: never for a relation without rows, and
 * never in a branch no row takes. Each row is handed a value of its own, equal to the one converted, as each
 * conversion made one: a value's scale is remembered here and there by the value itself (see
 * {@code FractionScale}), and two rows must not share one.
 */
final class ConstantTemporalCastFold {

    /** What a cast that is not folded is recorded as. */
    private static final Object UNFOLDED = new Object();

    /** Each cast of a literal carried out so far to what it converted to, or to {@link #UNFOLDED}. */
    private final Map<CastExpression, Object> folded = new LazyIdentityMap<CastExpression, Object>();

    /** Each folded cast shifted by an interval literal computed so far to its value, or to {@link #UNFOLDED}. */
    private final Map<BinaryOperationExpression, Object> shifted =
        new LazyIdentityMap<BinaryOperationExpression, Object>();

    /**
     * The value a cast converted to for an earlier row, where it is folded and the session stands as it did.
     *
     * @param cast the cast
     * @return a value equal to the one converted, or null where the cast is to be carried out
     */
    Object held(final CastExpression cast) {
        if (!(cast.getExpression() instanceof LiteralExpression)) {
            return null;
        }
        final Object kept = folded.get(cast);
        if (!(kept instanceof FoldedTemporalCast) || !readByAutoDetection()) {
            return null;
        }
        final FoldedTemporalCast conversion = (FoldedTemporalCast) kept;
        return conversion.convertedUnder(SessionZone.current(), SessionTimestampMapping.current())
            ? anew(conversion.value()) : null;
    }

    /**
     * Keeps what a cast converted to, where the cast is one that is folded.
     *
     * @param cast      the cast, carried out in full
     * @param converted what it converted to
     */
    void hold(final CastExpression cast, final Object converted) {
        if (!(cast.getExpression() instanceof LiteralExpression) || folded.get(cast) == UNFOLDED) {
            return;
        }
        if (!folds(cast) || !isTemporal(converted)) {
            folded.put(cast, UNFOLDED);
        } else if (readByAutoDetection()) {
            folded.put(cast, new FoldedTemporalCast(converted, SessionZone.current(),
                SessionTimestampMapping.current()));
        }
    }

    /**
     * The value a folded cast shifted by an interval literal computed to for an earlier row - the
     * {@code CAST('2026-06-01 00:00:00.000' AS TIMESTAMP_NTZ) - INTERVAL '7 DAY'} of a filter - where the session
     * stands as it did. The shift reads nothing of a row, and of the session what the cast reads: the zone.
     *
     * @param shift a sum or a difference
     * @return a value equal to the one computed, or null where the operation is to be carried out
     */
    Object heldShift(final BinaryOperationExpression shift) {
        final Object kept = shifted.get(shift);
        if (!(kept instanceof FoldedTemporalCast) || !readByAutoDetection()) {
            return null;
        }
        final FoldedTemporalCast computed = (FoldedTemporalCast) kept;
        return computed.convertedUnder(SessionZone.current(), SessionTimestampMapping.current())
            ? anew(computed.value()) : null;
    }

    /**
     * Keeps what a sum or a difference computed to, where it is one of a folded cast and an interval literal and
     * was carried out in full.
     *
     * @param shift    the operation
     * @param computed what it computed to
     */
    void holdShift(final BinaryOperationExpression shift, final Object computed) {
        if (shifted.get(shift) == UNFOLDED) {
            return;
        }
        final CastExpression cast = shiftedCast(shift);
        if (cast == null || !isTemporal(computed)) {
            shifted.put(shift, UNFOLDED);
        } else if (folded.get(cast) instanceof FoldedTemporalCast && readByAutoDetection()) {
            shifted.put(shift, new FoldedTemporalCast(computed, SessionZone.current(),
                SessionTimestampMapping.current()));
        }
    }

    /**
     * Whether an operation may be one {@link #heldShift} holds: a sum or a difference with an interval on its right.
     * Asked before the operation's node is looked up, so that other arithmetic pays nothing for the fold.
     */
    static boolean mayShift(final BinaryOperationExpression operation) {
        return (operation.getOperator() == BinaryOperator.ADD || operation.getOperator() == BinaryOperator.SUBTRACT)
            && operation.getRight() instanceof IntervalExpression;
    }

    /** The cast a sum or a difference shifts by an interval literal on its right, or null for any other. */
    private static CastExpression shiftedCast(final BinaryOperationExpression shift) {
        if (!(shift.getRight() instanceof IntervalExpression)) {
            return null;
        }
        final Expression value = shift.getLeft();
        final Expression interval = shift.getRight();
        if (!(value instanceof CastExpression) || !(((CastExpression) value).getExpression() instanceof LiteralExpression)
                || !folds((CastExpression) value)) {
            return null;
        }
        for (IntervalExpression part = (IntervalExpression) interval; part != null; part = part.getRest()) {
            if (part.getLiteral() == null && !(part.getValueExpression() instanceof LiteralExpression)) {
                return null;
            }
        }
        return (CastExpression) value;
    }

    /** Whether a cast of a literal is one of a text to a date, a time or a timestamp, and no TRY_CAST. */
    private static boolean folds(final CastExpression cast) {
        return !cast.isTryMode() && ((LiteralExpression) cast.getExpression()).getValue() instanceof String
            && TypeInferencer.typeForName(cast.getTargetType()) instanceof DateTimeType;
    }

    /** Whether no input format is set, so that a text is read by AUTO detection, the zone and the mapping alone. */
    private static boolean readByAutoDetection() {
        return SessionInputFormats.date() == null && SessionInputFormats.time() == null
            && SessionInputFormats.timestamp() == null;
    }

    private static boolean isTemporal(final Object value) {
        return value instanceof LocalDateTime || value instanceof LocalDate || value instanceof LocalTime
            || value instanceof OffsetDateTime || value instanceof ZonedDateTime;
    }

    /** A value equal to a converted one and made as a conversion makes it: a value no other row holds. */
    private static Object anew(final Object value) {
        if (value instanceof LocalDateTime) {
            final LocalDateTime at = (LocalDateTime) value;
            return LocalDateTime.of(at.toLocalDate(), at.toLocalTime());
        }
        if (value instanceof LocalDate) {
            final LocalDate date = (LocalDate) value;
            return LocalDate.of(date.getYear(), date.getMonthValue(), date.getDayOfMonth());
        }
        if (value instanceof LocalTime) {
            // As java.time makes a time: a whole hour is the one value there is of it, any other time its own.
            final LocalTime time = (LocalTime) value;
            return LocalTime.of(time.getHour(), time.getMinute(), time.getSecond(), time.getNano());
        }
        if (value instanceof OffsetDateTime) {
            final OffsetDateTime at = (OffsetDateTime) value;
            return OffsetDateTime.of(at.toLocalDateTime(), at.getOffset());
        }
        final ZonedDateTime at = (ZonedDateTime) value;
        final ZoneId zone = at.getZone();
        return ZonedDateTime.ofStrict(at.toLocalDateTime(), at.getOffset(), zone);
    }
}
