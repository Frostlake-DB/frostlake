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

import dev.frostlake.executor.ExpressionEvaluator;
import dev.frostlake.executor.SessionInputFormats;
import dev.frostlake.executor.SessionTimestampMapping;
import dev.frostlake.executor.SessionZone;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A cast of a text constant to a date, a time or a timestamp hands the rows after the first the value the first
 * converted: an equal value, never the same one, and only while the session reads text as it did.
 */
public class ConstantTemporalCastFoldTest {

    private static CastExpression cast(final String text) {
        return (CastExpression) ExpressionEvaluator.parse(text);
    }

    @Test
    public void aCastCarriedOutIsHeldAsAnEqualValueOfItsOwn() {
        final ConstantTemporalCastFold fold = new ConstantTemporalCastFold();
        final Object[] values = {LocalDateTime.of(2026, 6, 1, 10, 0, 0, 500), LocalDate.of(2026, 6, 1),
            OffsetDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneOffset.ofHours(-7)),
            ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneOffset.ofHours(3)), LocalTime.of(12, 34, 56, 700)};
        final String[] targets = {"TIMESTAMP_NTZ", "DATE", "TIMESTAMP_LTZ", "TIMESTAMP_TZ", "TIME"};
        for (int i = 0; i < values.length; i++) {
            final CastExpression cast = cast("CAST('a text' AS " + targets[i] + ")");
            assertNull(fold.held(cast), "nothing is held before the cast is carried out");
            fold.hold(cast, values[i]);
            final Object first = fold.held(cast);
            final Object second = fold.held(cast);
            assertEquals(values[i], first);
            assertEquals(values[i].getClass(), first.getClass());
            assertNotSame(values[i], first, targets[i]);
            assertNotSame(first, second, targets[i]);
        }
    }

    @Test
    public void aWholeHourIsTheOneValueThereIsOfIt() {
        final ConstantTemporalCastFold fold = new ConstantTemporalCastFold();
        final CastExpression cast = cast("'13:00'::TIME");
        fold.hold(cast, LocalTime.of(13, 0));
        assertEquals(LocalTime.of(13, 0), fold.held(cast));
    }

    @Test
    public void onlyACastOfATextLiteralToADateATimeOrATimestampIsHeld() {
        final ConstantTemporalCastFold fold = new ConstantTemporalCastFold();
        final LocalDateTime value = LocalDateTime.of(2026, 6, 1, 10, 0);
        final String[] unfolded = {"TRY_CAST('2026-06-01 10:00:00' AS TIMESTAMP_NTZ)", "1780000000::TIMESTAMP_NTZ",
            "c::TIMESTAMP_NTZ", "('2026-06-01' || ' 10:00:00')::TIMESTAMP_NTZ", "'2026-06-01 10:00:00'::VARCHAR",
            "'5'::INT"};
        for (final String text : unfolded) {
            final CastExpression cast = cast(text);
            fold.hold(cast, value);
            assertNull(fold.held(cast), text);
        }
        final CastExpression notATemporal = cast("'2026-06-01 10:00:00'::TIMESTAMP_NTZ");
        fold.hold(notATemporal, "a text");
        assertNull(fold.held(notATemporal), "a conversion that answered no date, time or timestamp");
        fold.hold(notATemporal, value);
        assertNull(fold.held(notATemporal), "and is not looked at again");
    }

    @Test
    public void aValueIsHandedOutOnlyWhileTheSessionReadsTextAsItDid() {
        final ConstantTemporalCastFold fold = new ConstantTemporalCastFold();
        final CastExpression cast = cast("'2026-06-01 10:00:00'::TIMESTAMP_LTZ");
        final OffsetDateTime value = OffsetDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneOffset.UTC);
        fold.hold(cast, value);
        assertEquals(value, fold.held(cast));

        final ZoneId zoneBefore = SessionZone.pin("America/Los_Angeles");
        try {
            assertNull(fold.held(cast), "under another zone the text is read again");
            final OffsetDateTime there = OffsetDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneOffset.ofHours(-7));
            fold.hold(cast, there);
            assertEquals(there, fold.held(cast), "and what it reads there is held for that zone");
        } finally {
            SessionZone.restore(zoneBefore);
        }
        assertNull(fold.held(cast), "back under the first zone the value of the other is not handed out");
        fold.hold(cast, value);
        assertEquals(value, fold.held(cast));

        final String mappingBefore = SessionTimestampMapping.pin("TIMESTAMP_TZ");
        try {
            assertNull(fold.held(cast), "under another meaning of TIMESTAMP the text is read again");
        } finally {
            SessionTimestampMapping.restore(mappingBefore);
        }
        assertEquals(value, fold.held(cast));

        for (final String format : new String[] {SessionInputFormats.DATE, SessionInputFormats.TIME,
            SessionInputFormats.TIMESTAMP}) {
            final Map<String, String> formatsBefore = SessionInputFormats.pin(
                Collections.singletonMap(format, "DD/MM/YYYY"));
            try {
                assertNull(fold.held(cast), "an input format reads by its own rules: " + format);
                final ConstantTemporalCastFold under = new ConstantTemporalCastFold();
                under.hold(cast, value);
                assertNull(under.held(cast), "and nothing read under one is held: " + format);
            } finally {
                SessionInputFormats.restore(formatsBefore);
            }
        }
        assertEquals(value, fold.held(cast));
    }
}
