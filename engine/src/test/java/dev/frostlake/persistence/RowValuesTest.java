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

package dev.frostlake.persistence;

import dev.frostlake.storage.Row;
import dev.frostlake.values.BinaryValue;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A row of a checkpoint reads back as it was written, each value of its class, whatever a cell holds. */
public class RowValuesTest {

    private static Row[] readBack(final long[] ids, final Row... rows) throws IOException {
        final RowValues values = new RowValues();
        for (int i = 0; i < rows.length; i++) {
            values.add(rows[i], 7L + i);
        }
        assertEquals(rows.length, values.count());
        final byte[] frame = values.finish();
        assertEquals(0, values.count());
        return RowValues.read(frame, rows.length, ids);
    }

    private static void assertKept(final Object... cells) throws IOException {
        final Row read = readBack(new long[1], new Row(cells))[0];
        assertEquals(cells.length, read.size());
        for (int i = 0; i < cells.length; i++) {
            assertEquals(cells[i], read.getValue(i));
            assertEquals(cells[i] == null ? null : cells[i].getClass(),
                read.getValue(i) == null ? null : read.getValue(i).getClass());
        }
    }

    @Test
    public void textsKeepEveryCharacter() throws IOException {
        assertKept("", "plain", "\u0000\u007f", "\u0080", "\u017c\u00f3\u0142w", "\ud83d\ude00", "half \ud83d",
            "\ude00 half",
            "x".repeat(200_000), "\u017c".repeat(200_000));
    }

    @Test
    public void numbersKeepTheirClassAndScale() throws IOException {
        assertKept(Long.valueOf(0), Long.valueOf(Long.MIN_VALUE), Long.valueOf(Long.MAX_VALUE),
            Integer.valueOf(Integer.MIN_VALUE), new BigDecimal("1.50"), new BigDecimal("-0.00"),
            BigDecimal.valueOf(Long.MIN_VALUE, 5), new BigDecimal(new BigInteger("9223372036854775808"), 0),
            new BigDecimal("-99999999999999999999999999999999999999"), new BigDecimal("1E+30"),
            Double.valueOf(-0.0d), Double.valueOf(Double.NaN), Double.valueOf(Double.NEGATIVE_INFINITY),
            Double.valueOf(Double.MIN_VALUE), Boolean.TRUE, Boolean.FALSE, null);
        final long bits = 0x7ff8000000000001L;
        final Row read = readBack(new long[1], new Row(Double.longBitsToDouble(bits)))[0];
        assertEquals(bits, Double.doubleToRawLongBits((Double) read.getValue(0)));
    }

    @Test
    public void datesAndTimesKeepEveryNanosecond() throws IOException {
        assertKept(LocalDate.of(-4712, 1, 1), LocalDate.of(9999, 12, 31), LocalTime.MIDNIGHT, LocalTime.MAX,
            LocalDateTime.of(1969, 12, 31, 23, 59, 59, 999_999_999), LocalDateTime.of(2024, 2, 29, 0, 0),
            OffsetDateTime.of(2024, 1, 1, 1, 2, 3, 4, ZoneOffset.ofHoursMinutes(5, 45)),
            ZonedDateTime.of(2024, 10, 27, 2, 30, 0, 1, ZoneId.of("Europe/Warsaw")));
    }

    @Test
    public void documentsAndBinariesAreKept() throws IOException {
        assertKept(BinaryValue.of(new byte[] {0, -1, 127}),
            VariantValue.of("{\"a\":[1,2.50,null,\"x\"]}"), "after",
            VariantValue.of("[]"));
    }

    @Test
    public void rowsKeepTheirIdentitiesAndWidths() throws IOException {
        final long[] ids = new long[3];
        final Row[] read = readBack(ids, new Row(), new Row("a", null), new Row(1L));
        assertEquals("[7, 8, 9]", Arrays.toString(ids));
        assertEquals("[[], [a, null], [1]]", Arrays.toString(read));
    }

    @Test
    public void aLongTextSeveralRowsHoldIsOneObjectAgain() throws IOException {
        final String shared = "x".repeat(64);
        final String equal = new String(shared.toCharArray());
        final Row[] read = readBack(new long[3], new Row(shared), new Row(shared), new Row(equal));
        assertSame(read[0].getValue(0), read[1].getValue(0));
        assertNotSame(read[0].getValue(0), read[2].getValue(0));
        assertEquals(shared, read[2].getValue(0));
    }

    @Test
    public void bytesThatAreNoRowsAreRefused() throws IOException {
        final RowValues values = new RowValues();
        values.add(new Row("abc"), 1L);
        final byte[] frame = values.finish();
        frame[Long.BYTES + Integer.BYTES] = 99;
        assertEquals("it holds a value of kind 99, which this version does not know",
            assertThrows(IOException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    RowValues.read(frame, 1, new long[1]);
                }
            }).getMessage());
    }
}
