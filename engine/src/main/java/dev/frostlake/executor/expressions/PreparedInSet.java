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

import dev.frostlake.executor.DeferredFault;
import dev.frostlake.executor.QueryMemory;
import dev.frostlake.storage.Row;
import dev.frostlake.types.DecimalText;
import dev.frostlake.values.VariantValue;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.StringNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A membership index over a subquery's first-column values, built once for an uncorrelated
 * {@code value IN (subquery)} so each outer row is an O(1) probe instead of an O(subqueryRows) linear
 * scan — turning the membership test from O(outer × sub) into O(outer + sub).
 *
 * <p>It answers only a probe of the kind every member is, where hashing is the comparison's own: two Numbers
 * compare numerically and scale-insensitively (like {@code BigDecimal.compareTo} — so {@code 5}, {@code 5L},
 * {@code 5.0} are equal, and a FLOAT beside an exact number meets it as the nearest double, so
 * {@code 1234567890123456789::FLOAT} is among exact members holding 1234567890123456768), and two texts by their
 * characters. Any other pair converts as {@code value = member}
 * converts — a number against text reads the text as a number — so {@link #answers} turns such a probe back to
 * the caller's scan. The three-valued NULL rules live in the CALLER: it never probes a NULL, and turns a miss
 * into UNKNOWN when {@link #hasNull()} says the set held a NULL member.
 *
 * <p>A VARIANT that holds a plain string is a text here, on either side: beside a text it compares as its content,
 * and two such VARIANTs are equal when their contents are. A VARIANT that holds an exact number is an exact number
 * here, as long as every member is exact: beside a number, and beside another such VARIANT, it compares by value. A
 * VARIANT holding anything else — a FLOAT, a boolean, a JSON null, an array, an object, or a DATE, a UUID or a
 * DECFLOAT, which read as strings and are none — is compared member by member.
 */
public class PreparedInSet {

    /** The exact members, by value. */
    private final Set<String> numericKeys = new HashSet<>();
    /** The FLOAT members. */
    private final Set<Double> floatKeys = new HashSet<>();
    /** The exact members as doubles, made for the first FLOAT probe. */
    private volatile Set<Double> exactAsDoubles;
    private final Set<String> stringKeys = new HashSet<>();
    private boolean containsNull;
    /** Whether every member that is not NULL is a Number. */
    private boolean onlyNumbers = true;
    /** Whether every member that is not NULL is a text, or a VARIANT holding a plain string. */
    private boolean onlyTexts = true;
    /** Whether every member that is not NULL is an exact number, or a VARIANT holding one. */
    private boolean onlyExactNumbers = true;

    /** Whether every member that is not NULL is a text, none a VARIANT holding one. */
    private boolean onlyBareTexts = true;
    /** The numbers the members' texts spell, once asked for: null until then, and the set itself where one spells none. */
    private volatile PreparedInSet spelledNumbers;

    public static PreparedInSet build(final List<Row> rows) {
        QueryMemory.keepEntries(rows.size());
        final PreparedInSet set = new PreparedInSet();
        for (final Row row : rows) {
            final Object v = DeferredFault.read(row.getValue(0));
            if (v == null) {
                set.containsNull = true;
                continue;
            }
            final String text = plainText(v);
            final Number exact = exactNumber(v);
            set.stringKeys.add(text != null ? text : v.toString());
            set.onlyNumbers = set.onlyNumbers && v instanceof Number;
            set.onlyTexts = set.onlyTexts && text != null;
            set.onlyBareTexts = set.onlyBareTexts && v instanceof String;
            set.onlyExactNumbers = set.onlyExactNumbers && exact != null;
            if (exact != null) {
                set.numericKeys.add(numericKey(exact));
            } else if (v instanceof Number) {
                set.floatKeys.add(floatKey((Number) v));
            }
        }
        return set;
    }

    /** True when the indexed subquery column contained at least one NULL member. */
    public boolean hasNull() {
        return containsNull;
    }

    /**
     * Whether the index settles a probe: a number against members that are all numbers, an exact number against
     * members that are all exact, a text against members that are all texts — a VARIANT holding an exact number
     * or a plain string being one of them. Any other probe is compared member by member, as the comparison
     * converts it.
     *
     * @param value the probe, not NULL
     * @return whether {@link #contains} answers it
     */
    public boolean answers(final Object value) {
        if (value instanceof Number) {
            return onlyNumbers || onlyExactNumbers && exactNumber(value) != null;
        }
        if (value instanceof VariantValue) {
            return onlyTexts && plainText(value) != null || onlyExactNumbers && exactNumber(value) != null;
        }
        return value instanceof String && onlyTexts;
    }

    /** True iff {@code value} would equal some indexed value under the engine's IN equality. */
    public boolean contains(final Object value) {
        if (value == null) {
            return containsNull;
        }
        if (value instanceof VariantValue) {
            final Number exact = exactNumber(value);
            if (exact != null) {
                return numericKeys.contains(numericKey(exact));
            }
            final String text = plainText(value);
            return stringKeys.contains(text != null ? text : value.toString());
        }
        if (value instanceof Number) {
            final Number exact = exactNumber(value);
            if (exact != null) {
                return numericKeys.contains(numericKey(exact))
                    || !floatKeys.isEmpty() && floatKeys.contains(floatKey(exact));
            }
            final Double probe = floatKey((Number) value);
            return floatKeys.contains(probe) || !numericKeys.isEmpty() && exactAsDoubles().contains(probe);
        }
        return stringKeys.contains(value.toString());
    }

    /**
     * The members as a number beside them reads them, where each is a text written in plain digits (see
     * {@link SpelledNumberKeys}).
     *
     * @return the index of the numbers they spell, or null where some member is anything else
     */
    PreparedInSet spelledNumbers() {
        PreparedInSet numbers = spelledNumbers;
        if (numbers == null) {
            numbers = new PreparedInSet();
            numbers.containsNull = containsNull;
            for (final String text : stringKeys) {
                final BigDecimal number = onlyBareTexts ? SpelledNumberKeys.numberOf(text) : null;
                if (number == null) {
                    numbers = this;
                    break;
                }
                numbers.numericKeys.add(numericKey(number));
            }
            spelledNumbers = numbers;
        }
        return numbers == this ? null : numbers;
    }

    /** The text of a text or of a VARIANT holding a plain string; null for any other value. */
    static String plainText(final Object value) {
        if (value instanceof String) {
            return (String) value;
        }
        if (!(value instanceof VariantValue) || ((VariantValue) value).isContainerValue()) {
            return null;
        }
        final JsonNode node = ((VariantValue) value).node();
        // A UUID, a DECFLOAT, a DATE and their like sit in string nodes of their own and equal no plain string.
        return node != null && node.getClass() == StringNode.class ? node.asText() : null;
    }

    /** The number of an exact number or of a VARIANT holding one; null for a FLOAT and any other value. */
    static Number exactNumber(final Object value) {
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte
                || value instanceof BigDecimal || value instanceof BigInteger) {
            return (Number) value;
        }
        if (!(value instanceof VariantValue) || ((VariantValue) value).isContainerValue()) {
            return null;
        }
        final JsonNode node = ((VariantValue) value).node();
        return node != null && node.isNumber() && !node.isDouble() && !node.isFloat() ? node.decimalValue() : null;
    }

    private Set<Double> exactAsDoubles() {
        Set<Double> doubles = exactAsDoubles;
        if (doubles == null) {
            doubles = new HashSet<>();
            for (final String key : numericKeys) {
                doubles.add(floatKey(DecimalText.parse(key)));
            }
            exactAsDoubles = doubles;
        }
        return doubles;
    }

    /** The key two exact numbers of one value share. */
    private static String numericKey(final Number number) {
        return DecimalText.parse(number.toString()).stripTrailingZeros().toPlainString();
    }

    /** The key a number has beside a FLOAT: its double, the two zeros one. */
    private static Double floatKey(final Number number) {
        final double value = number.doubleValue();
        return Double.valueOf(value == 0 ? 0.0 : value);
    }
}
