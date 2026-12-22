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

package dev.frostlake.functions.vector;

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * VECTOR_TRUNC reads its dimension in 32 bits, and every negative dimension compiles. Each row read under it
 * sizes the result as four bytes an element, in 32 bits: a negative size is refused as a dimension below zero
 * (live answers an internal error here), a size past 16777216 bytes is too long to return, and any other size
 * reads the empty vector. A dimension below 32 bits wraps, so -2147483649 is 2,147,483,647 and refused as too
 * large at its sign. Every other cell is live-verified.
 */
public class VectorTruncNegativeDimensionTest extends BaseDatabaseTest {

    /** How the account fails such a row: an internal error, which the engine does not imitate. */
    private static final String LIVE_INCIDENT = "SQL execution internal error:";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE vec_store (v VECTOR(FLOAT,3))");
        engine.execute("CREATE TABLE vec_rows (v VECTOR(FLOAT,3))");
        engine.execute("INSERT INTO vec_rows SELECT [1,2,3]::VECTOR(FLOAT,3)");
    }

    private String refusal(final String sql) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        });
        return String.valueOf(refused.getMessage());
    }

    private void assertRowRefused(final String dimension, final String refusal) {
        if (isLiveSnowflake()) {
            assertTrue(refusal.startsWith(LIVE_INCIDENT), dimension + " -> " + refusal);
        } else {
            assertEquals("Requested truncation dimension " + dimension
                + " for VECTOR_TRUNC should be greater than or equal to 0.", refusal);
        }
    }

    @Test
    public void everyNegativeDimensionIsRefusedForEachRow() {
        for (final String dimension : new String[] {"-2", "-3", "-100", "-4096", "-1073741825", "-1610612736"}) {
            final String failed = refusal("SELECT VECTOR_TRUNC(v, " + dimension + ") FROM vec_rows");
            assertRowRefused(dimension, failed);
        }
        assertRowRefused("-2", refusal("SELECT VECTOR_TRUNC([1,2,3]::VECTOR(FLOAT,3), -2)"));
        // The alias is refused under the function's own name.
        assertRowRefused("-1", refusal("SELECT VECTOR_TRUNCATE(v, -1) FROM vec_rows"));
        assertEquals(0, engine.executeQuery("SELECT VECTOR_TRUNC(v, -2) IS NULL FROM vec_store").getRows().size());
    }

    @Test
    public void aWrappedSizeReadsTheEmptyVector() {
        for (final String dimension : new String[] {"-2147483648", "-2147483647", "-2147483644", "-1073741824",
            "-1073741823"}) {
            assertEquals("[]", String.valueOf(engine.executeQuery("SELECT VECTOR_TRUNC(v, " + dimension
                + ") FROM vec_rows").getRows().get(0).getValue(0)), dimension);
        }
    }

    @Test
    public void aWrappedSizePastTheValueLimitIsTooLong() {
        assertEquals("Cannot return value of length 1073741824 as it exceeds the maximum length of 16777216",
            refusal("SELECT VECTOR_TRUNC(v, -1879048192) FROM vec_rows"));
        assertEquals("Cannot return value of length 1073741824 as it exceeds the maximum length of 16777216",
            refusal("SELECT VECTOR_TRUNC(v, -805306368) FROM vec_rows"));
    }

    @Test
    public void aDimensionBelowThirtyTwoBitsWraps() {
        assertEquals("SQL compilation error: error line 1 at position 23\nRequested truncation dimension 2,147,483,647 for "
            + "VECTOR_TRUNC should be less than or equal to the dimension of the provided vector (3).",
            refusal("SELECT VECTOR_TRUNC(v, -2147483649) FROM vec_rows"));
    }

    @Test
    public void aBadCastInsideStillFailsItsRow() {
        assertEquals("Cannot convert an array with missing elements to a vector. Compact the array to a dense "
                + "representation first using ARRAY_COMPACT.",
            refusal("SELECT VECTOR_TRUNC([1,2,NULL]::VECTOR(FLOAT,3), -2)"));
    }
}
