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

package dev.frostlake.metastore;

import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamType;
import dev.frostlake.metastore.model.StreamVersion;
import dev.frostlake.metastore.model.StreamVersionKind;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Two statements that write a table within one millisecond leave its streams two versions a moment apart, in the order
 * they were written, so a listing ordered by the offset time tells them as they ran.
 */
public class StreamVersionMomentsTest {

    private static final LocalDateTime NOON = LocalDateTime.of(2026, 1, 2, 12, 0, 0);

    /** A version written past the stream's offset, the {@code place}th of them. */
    private static StreamVersion version(final Stream stream, final String table, final LocalDateTime time,
                                         final long place) {
        return new StreamVersion(table, time, StreamVersionKind.INSERT, 1L, 0L, 1L,
            stream.getOffsetSequence() + place);
    }

    private static String times(final Stream stream) {
        final StringBuilder told = new StringBuilder();
        final List<StreamVersion> pending = stream.getPendingVersions();
        for (final StreamVersion version : pending) {
            told.append(told.length() == 0 ? "" : ", ").append(version.getTime().toLocalTime());
        }
        return told.toString();
    }

    @Test
    public void versionsOfOneMillisecondFollowEachOther() {
        final Stream stream = new Stream("S", "D.S.T", StreamType.STANDARD);
        for (int i = 1; i <= 3; i++) {
            stream.addVersion(version(stream, "D.S.T", NOON.plusNanos(i), i));
        }
        stream.addVersion(version(stream, "D.S.T", NOON.plusNanos(2_000_000L), 4));
        stream.addVersion(version(stream, "D.S.T", NOON.plusNanos(9_000_000L), 5));
        assertEquals("12:00:00.000000001, 12:00:00.001, 12:00:00.002, 12:00:00.003, 12:00:00.009", times(stream));
    }

    @Test
    public void anotherTablesVersionAndAClockSetBackKeepTheirTimes() {
        final Stream stream = new Stream("S", "D.S.V", StreamType.STANDARD);
        stream.addVersion(version(stream, "D.S.T", NOON, 1));
        stream.addVersion(version(stream, "D.S.U", NOON, 2));
        stream.addVersion(version(stream, "D.S.T", NOON.minusHours(1), 3));
        assertEquals("12:00, 12:00, 11:00", times(stream));
    }
}
