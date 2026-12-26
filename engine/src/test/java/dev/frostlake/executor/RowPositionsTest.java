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

import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Each row of a target is found at its own position, whatever order the rows are asked in. */
public class RowPositionsTest {

    private static final Row A = new Row("same");
    private static final Row B = new Row("same");
    private static final Row C = new Row("other");
    private static final Row ABSENT = new Row("same");

    private static String taken(final List<Row> rows, final Row... asked) {
        final RowPositions positions = new RowPositions(rows);
        final StringBuilder answers = new StringBuilder();
        for (final Row row : asked) {
            answers.append(positions.take(row)).append(' ');
        }
        return answers.toString().trim();
    }

    @Test
    public void rowsOfTheSameValuesAreToldApart() {
        assertEquals("0 1 2", taken(Arrays.asList(A, B, C), A, B, C));
        assertEquals("1", taken(Arrays.asList(A, B, C), B));
    }

    @Test
    public void rowsAskedOutOfOrderAreFound() {
        assertEquals("2 0 1", taken(Arrays.asList(A, B, C), C, A, B));
        assertEquals("1 0 null", taken(Arrays.asList(A, B, C), B, A, A));
    }

    @Test
    public void aRowThatStandsTwiceAnswersEachPositionOnce() {
        assertEquals("0 2 null", taken(Arrays.asList(A, B, A), A, A, A));
        assertEquals("1 2 0", taken(Arrays.asList(A, B, A), B, A, A));
        assertNull(new RowPositions(Arrays.asList(A, B)).take(ABSENT));
    }
}
