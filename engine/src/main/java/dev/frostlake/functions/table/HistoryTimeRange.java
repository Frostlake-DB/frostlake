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
package dev.frostlake.functions.table;

import dev.frostlake.executor.SessionZone;
import dev.frostlake.executor.SqlCompilationError;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;

/**
 * The time range a history function takes as two arguments, {@code <name>_START} and {@code <name>_END}, both of them
 * optional and inclusive. Times are compared at the millisecond the listed rows show, so a bound read back from a row
 * meets that row.
 */
final class HistoryTimeRange {

    /** How old a range's start may be: seven days, which TASK_HISTORY takes with three hours to spare. */
    static final Duration KEPT_FOR = Duration.ofDays(7);
    static final Duration TASKS_KEPT_FOR = KEPT_FOR.plusHours(3);

    private final Instant start;
    private final Instant end;

    /**
     * @param function  the function, named by a refusal
     * @param name      the arguments' common name, such as {@code SCHEDULED_TIME_RANGE}
     * @param namedArgs the call's arguments
     * @param keptFor   how old the range's start may be
     */
    HistoryTimeRange(final String function, final String name, final Map<String, Object> namedArgs,
                     final Duration keptFor) {
        this.start = instant(function, namedArgs.get(name + "_START"));
        requireKept(start, keptFor);
        this.end = instant(function, namedArgs.get(name + "_END"));
    }

    /**
     * Refuses a bound older than the history a function lists (live-verified).
     *
     * @param bound   the bound, or null when the call names none
     * @param keptFor how far back the history goes
     */
    static void requireKept(final Instant bound, final Duration keptFor) {
        if (bound != null && bound.isBefore(Instant.now().minus(keptFor))) {
            throw new RuntimeException(SqlCompilationError.of("Cannot retrieve data from more than "
                + keptFor.toDays() + " days ago"));
        }
    }

    /** Whether the range names its end, which leaves out whatever has no time yet. */
    boolean isEnded() {
        return end != null;
    }

    /** Whether an instant falls in the range. */
    boolean holds(final Instant at) {
        final Instant shown = at.truncatedTo(ChronoUnit.MILLIS);
        return (start == null || !shown.isBefore(start)) && (end == null || !shown.isAfter(end));
    }

    /** A bound: a timestamp value, or ISO-8601 text; one without a zone reads in the session's. */
    private static Instant instant(final String function, final Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant) {
            return (Instant) value;
        }
        if (value instanceof OffsetDateTime) {
            return ((OffsetDateTime) value).toInstant();
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).toInstant();
        }
        if (value instanceof LocalDateTime) {
            return ((LocalDateTime) value).atZone(SessionZone.current()).toInstant();
        }
        final String written = TaskGraphRuns.text(value).trim();
        final String text = written.replace(' ', 'T');
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (final DateTimeParseException notOffset) {
            try {
                return LocalDateTime.parse(text).atZone(SessionZone.current()).toInstant();
            } catch (final DateTimeParseException notLocal) {
                throw new RuntimeException("Invalid argument for " + function + ": '" + written.toUpperCase(Locale.ROOT)
                    + "' is not a timestamp.");
            }
        }
    }
}
