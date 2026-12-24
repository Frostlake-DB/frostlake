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

import dev.frostlake.ConstructedThrowables;
import dev.frostlake.ProbedWork;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A text join key buckets as the number it spells, so that it meets the number itself, and as its upper-case text
 * when it spells none. Which of the two is asked of the text's characters: a key column of identifiers, many of
 * which start with a digit, is bucketed without an exception constructed for any of them.
 */
public class JoinKeyNumberTextTest {

    private static final String[] IDENTIFIERS = {"3f2a9c1e-7b4d-4e8a-9f3c-2d1e5a6b7c8d", "0b7d", "12ab", "1.2.3",
        "7-eleven", "0x10", "1e", "9f", "", " ", "-", "+", ".", "NaNa", "Infinite", "2025-03-01", "12:34", "1,000",
        "host-17", "A1", "\u0664\u0668"};

    @TempDir
    private Path scratch;

    @Test
    public void aTextThatSpellsANumberBucketsAsThatNumber() {
        assertEquals(Double.valueOf(999001.0), JoinOperator.bucketValue("999001"));
        assertEquals(Double.valueOf(42.0), JoinOperator.bucketValue(" 42 "));
        assertEquals(Double.valueOf(100.0), JoinOperator.bucketValue("1e2"));
        assertEquals(Double.valueOf(-0.5), JoinOperator.bucketValue("-.5"));
        assertEquals(Double.valueOf(8.0), JoinOperator.bucketValue("0x1p3"));
        assertEquals(Double.valueOf(Double.NaN), JoinOperator.bucketValue("NaN"));
        assertEquals(Double.valueOf(Double.NEGATIVE_INFINITY), JoinOperator.bucketValue("-Infinity"));
        assertEquals(JoinOperator.bucketValue(999001L), JoinOperator.bucketValue("999001"));
    }

    @Test
    public void aTextThatSpellsNoNumberBucketsAsItsUpperCaseText() {
        assertEquals("3F2A9C1E-7B4D-4E8A-9F3C-2D1E5A6B7C8D",
            JoinOperator.bucketValue("3f2a9c1e-7b4d-4e8a-9f3c-2d1e5a6b7c8d"));
        assertEquals("12AB", JoinOperator.bucketValue("12ab"));
        assertEquals("1.2.3", JoinOperator.bucketValue("1.2.3"));
        assertEquals("0X10", JoinOperator.bucketValue("0x10"));
        assertEquals("", JoinOperator.bucketValue(""));
        assertEquals(" A1 ", JoinOperator.bucketValue(" a1 "));
    }

    @Test
    public void identifiersAreBucketedWithoutAnExceptionConstructed() throws Exception {
        assumeTrue(ConstructedThrowables.recorded());
        final List<String> constructed = ConstructedThrowables.during(scratch, new ProbedWork() {
            @Override
            public void run() {
                for (final String identifier : IDENTIFIERS) {
                    JoinOperator.bucketValue(identifier);
                }
            }
        });
        assertEquals(Collections.emptyList(), constructed);
    }
}
