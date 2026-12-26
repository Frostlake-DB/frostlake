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

import dev.frostlake.functions.scalar.ArrayFunctionHelper;
import dev.frostlake.storage.Row;
import dev.frostlake.values.DecfloatTextNode;
import dev.frostlake.values.UuidTextNode;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The membership index of an IN over a subquery settles a VARIANT probe and VARIANT members where hashing is the
 * comparison's own — a VARIANT holding a plain string among texts, a VARIANT holding an exact number among exact
 * numbers — and whatever it settles, it answers as comparing the probe with every member does.
 */
public class PreparedInSetVariantTest {

    private static final VariantValue DECFLOAT = DecfloatTextNode.variantOf(new BigDecimal("1.5"));

    private static final VariantValue UUID = UuidTextNode.variantOf("123e4567-e89b-12d3-a456-426614174000");

    private static final VariantValue DATE =
        VariantValue.ofNode(ArrayFunctionHelper.toNode(ArrayFunctionHelper.MAPPER, LocalDate.of(2024, 1, 1)));

    private static final List<Object> TEXTS = Arrays.<Object>asList("abc", "ABC", "abc ", "1", "1.0", "", "true",
        "null", "[1]", "2024-01-01", "x", VariantValue.of("\"abc\""), VariantValue.of("\"ABC\""),
        VariantValue.of("\"1\""), VariantValue.of("\"\""), VariantValue.of("\"y\""), VariantValue.of("\"true\""),
        VariantValue.of("\"2024-01-01\""));

    private static final List<Object> EXACT_NUMBERS = Arrays.<Object>asList(Long.valueOf(1), Long.valueOf(12),
        Integer.valueOf(0), new BigDecimal("1.50"), new BigDecimal("12345678901234567890"), new BigDecimal("1E+3"),
        VariantValue.of("1"), VariantValue.of("1.0"), VariantValue.of("1.5"), VariantValue.of("12345678901234567890"),
        VariantValue.of("1000"), VariantValue.of("7"), VariantValue.of("0.0"));

    private static final List<Object> OTHERS = Arrays.<Object>asList(Double.valueOf(1.0), Double.valueOf(1.5),
        Double.valueOf(1000.0), Double.valueOf(Double.NaN), floatVariant(1.5), floatVariant(1000.0),
        VariantValue.of("true"), VariantValue.of("null"), VariantValue.of("[1]"),
        VariantValue.of("{\"a\":1}"), DECFLOAT, UUID, DATE, Boolean.TRUE);

    /** A VARIANT holding a FLOAT. */
    private static VariantValue floatVariant(final double value) {
        return VariantValue.ofNode(ArrayFunctionHelper.MAPPER.getNodeFactory().numberNode(value));
    }

    private static PreparedInSet setOf(final List<Object> members) {
        final List<Row> rows = new ArrayList<>();
        for (final Object member : members) {
            rows.add(Row.of(new ArrayList<>(Collections.singletonList(member))));
        }
        return PreparedInSet.build(rows);
    }

    /** Whether comparing the probe with every member finds one equal; null when a comparison refuses. */
    private static Boolean scanned(final Object probe, final List<Object> members) {
        boolean matched = false;
        for (final Object member : members) {
            if (member == null) {
                continue;
            }
            try {
                matched = matched || ExpressionArithmetic.keyEquals(probe, member);
            } catch (final RuntimeException refused) {
                return null;
            }
        }
        return Boolean.valueOf(matched);
    }

    /** Asserts that every probe the index settles is answered as the scan answers it; counts the settled probes. */
    private static int assertSettledAsScanned(final List<Object> members, final List<Object> probes) {
        final PreparedInSet set = setOf(members);
        int settled = 0;
        for (final Object probe : probes) {
            if (!set.answers(probe)) {
                continue;
            }
            settled++;
            final String told = probe.getClass().getSimpleName() + " " + probe + " in " + members;
            assertEquals(scanned(probe, members), Boolean.valueOf(set.contains(probe)), told);
        }
        return settled;
    }

    private static List<Object> everyValue() {
        final List<Object> all = new ArrayList<>(TEXTS);
        all.addAll(EXACT_NUMBERS);
        all.addAll(OTHERS);
        return all;
    }

    @Test
    public void aSettledProbeIsAnsweredAsTheScanAnswersIt() {
        final List<Object> probes = everyValue();
        final List<List<Object>> memberSets = new ArrayList<>();
        memberSets.add(TEXTS);
        memberSets.add(EXACT_NUMBERS);
        memberSets.add(OTHERS);
        memberSets.add(everyValue());
        final List<Object> textsAndNull = new ArrayList<>(TEXTS);
        textsAndNull.add(null);
        memberSets.add(textsAndNull);
        final List<Object> numbersAndFloat = new ArrayList<>(EXACT_NUMBERS);
        numbersAndFloat.add(Double.valueOf(1.5));
        memberSets.add(numbersAndFloat);
        // Every member alone, and every pair of members: a set of one kind and a set of two.
        for (final Object one : probes) {
            memberSets.add(Collections.singletonList(one));
            for (final Object other : probes) {
                memberSets.add(Arrays.asList(one, other));
            }
        }
        int settled = 0;
        for (final List<Object> members : memberSets) {
            settled += assertSettledAsScanned(members, probes);
        }
        assertTrue(settled > 5_000, "settled " + settled);
    }

    @Test
    public void aVariantHoldingAPlainStringIsATextAmongTexts() {
        final PreparedInSet set = setOf(TEXTS);
        assertTrue(set.answers("abc"));
        assertTrue(set.answers(VariantValue.of("\"abc\"")));
        assertTrue(set.contains(VariantValue.of("\"abc \"")));
        assertTrue(set.contains("y"));
        assertFalse(set.contains(VariantValue.of("\"Y\"")));
        // A number, a boolean, a JSON null, an array, a DATE, a UUID and a DECFLOAT are compared member by member.
        assertFalse(set.answers(VariantValue.of("1")));
        assertFalse(set.answers(VariantValue.of("true")));
        assertFalse(set.answers(VariantValue.of("null")));
        assertFalse(set.answers(VariantValue.of("[1]")));
        assertFalse(set.answers(DECFLOAT));
        assertFalse(set.answers(UUID));
        assertFalse(set.answers(DATE));
        final List<Object> withADate = new ArrayList<>(TEXTS);
        withADate.add(DATE);
        assertFalse(setOf(withADate).answers("abc"));
    }

    @Test
    public void aVariantHoldingAnExactNumberIsANumberAmongExactNumbers() {
        final PreparedInSet set = setOf(EXACT_NUMBERS);
        assertTrue(set.answers(Long.valueOf(7)));
        assertTrue(set.answers(VariantValue.of("7")));
        assertTrue(set.contains(Long.valueOf(7)));
        assertTrue(set.contains(VariantValue.of("12.00")));
        assertTrue(set.contains(new BigDecimal("1000.0")));
        assertFalse(set.contains(VariantValue.of("8")));
        // A FLOAT compares as a double beside a number and exactly beside a VARIANT, so it is not settled here.
        assertFalse(set.answers(Double.valueOf(1.0)));
        assertFalse(set.answers(floatVariant(1.5)));
        final List<Object> withAFloat = new ArrayList<>(EXACT_NUMBERS);
        withAFloat.add(Double.valueOf(2.0));
        assertFalse(setOf(withAFloat).answers(VariantValue.of("7")));
        assertFalse(setOf(withAFloat).answers(Long.valueOf(7)));
    }
}
