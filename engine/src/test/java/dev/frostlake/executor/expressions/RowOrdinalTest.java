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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The ordinal of the row an operator is evaluating ({@link RowOrdinal}): noted for each row, displaced by a nested
 * evaluation's rows and put back after each, and read as 0 where none is set. The ordinal a nested evaluation
 * displaces is handed back as one object for all of its rows.
 */
public class RowOrdinalTest {

    @Test
    public void anOperatorsRowsDisplaceNothingAndLeaveNothing() {
        assertEquals(0L, RowOrdinal.current());
        for (long row = 0; row < 300; row++) {
            final Long displaced = RowOrdinal.begin(row);
            assertNull(displaced, "nothing was set before row " + row);
            assertEquals(row, RowOrdinal.current());
            RowOrdinal.end(displaced);
            assertEquals(0L, RowOrdinal.current(), "cleared after row " + row);
        }
    }

    @Test
    public void aNestedEvaluationPutsTheOuterRowBack() {
        final Long nothing = RowOrdinal.begin(70000L);
        try {
            assertNull(nothing);
            Long first = null;
            for (long row = 0; row < 5; row++) {
                final Long displaced = RowOrdinal.begin(row);
                assertEquals(Long.valueOf(70000L), displaced);
                if (first == null) {
                    first = displaced;
                }
                assertSame(first, displaced, "the outer row's ordinal is one object for every inner row");
                assertEquals(row, RowOrdinal.current());
                final Long inner = RowOrdinal.begin(900000L + row);
                assertEquals(Long.valueOf(row), inner);
                assertEquals(900000L + row, RowOrdinal.current());
                RowOrdinal.end(inner);
                assertEquals(row, RowOrdinal.current());
                RowOrdinal.end(displaced);
                assertEquals(70000L, RowOrdinal.current(), "the outer row is back after inner row " + row);
            }
            final Long again = RowOrdinal.begin(70001L);
            assertEquals(Long.valueOf(70000L), again);
            RowOrdinal.end(again);
            assertEquals(70000L, RowOrdinal.current());
        } finally {
            RowOrdinal.end(nothing);
        }
        assertEquals(0L, RowOrdinal.current());
    }

    @Test
    public void anOrdinalOfZeroIsSetAndNotNothing() {
        final Long nothing = RowOrdinal.begin(0L);
        final Long zero = RowOrdinal.begin(5L);
        assertEquals(Long.valueOf(0L), zero, "row 0 was set, and is handed back as itself");
        RowOrdinal.end(zero);
        assertEquals(0L, RowOrdinal.current());
        final Long stillZero = RowOrdinal.begin(6L);
        assertEquals(Long.valueOf(0L), stillZero);
        RowOrdinal.end(stillZero);
        RowOrdinal.end(nothing);
        assertNull(RowOrdinal.begin(1L), "cleared: nothing is displaced");
        RowOrdinal.end(null);
    }
}
