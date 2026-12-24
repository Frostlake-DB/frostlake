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

import dev.frostlake.executor.expressions.ExpressionArithmetic;
import dev.frostlake.values.DecfloatTextNode;
import dev.frostlake.values.VariantJsonText;
import dev.frostlake.values.VariantValue;
import dev.frostlake.values.XmlVariants;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * The buckets of a join key whose two sides are columns of different kinds (see {@link JoinKeyReading}). The
 * comparison converts one side of such an equality before it compares, so each side is read here into the value the
 * comparison ends up comparing: two keys share a bucket whenever {@code =} finds the pair equal.
 *
 * <pre>
 *   a text beside a VARIANT     both by the text the VARIANT compares as: a string its content, a number, a
 *                               boolean, a JSON null, an array or an object its text, every character of it,
 *                               so that neither case nor a trailing blank is ignored
 *   a number beside a VARIANT   both by the number's value; a VARIANT holding no number meets no number
 *   a text beside a number      both by the value the text's digits spell
 * </pre>
 *
 * <p>A value the comparison does not compare that way is not bucketed, and the join then leaves every pair to its
 * condition: a BOOLEAN, a DATE, a TIME, a timestamp or a BINARY that a VARIANT column carries bare beside a text; a
 * text beside a number that is not written in plain digits, since one that reads as no number refuses the statement
 * whichever row it is compared with; a DECFLOAT beside a number; and any value of a carrier not named here.
 */
final class MixedJoinKeys {

    /** What {@link #bucket} answers for a value the buckets cannot stand for. */
    static final Object NOT_BUCKETED = new Object();

    /** The bucket of a VARIANT that holds no number, beside a number. */
    private static final Object NO_NUMBER = new Object();

    /** The longest text read as a number here: its value is far inside the range of a NUMBER. */
    private static final int LONGEST_PLAIN_NUMBER = 30;

    private MixedJoinKeys() {
    }

    /**
     * The bucket one side's key value falls in.
     *
     * @param reading how the side is read
     * @param raw     the value as carried
     * @return the bucket, null for NULL, or {@link #NOT_BUCKETED}
     */
    static Object bucket(final JoinKeyReading reading, final Object raw) {
        if (raw == null) {
            return null;
        }
        switch (reading) {
            case TEXT_BESIDE_VARIANT:
                return raw instanceof String ? raw : NOT_BUCKETED;
            case VARIANT_BESIDE_TEXT:
                return comparedText(raw);
            case NUMBER_BESIDE_VARIANT:
            case NUMBER_BESIDE_TEXT:
                return raw instanceof Number ? JoinOperator.bucketValue(raw) : NOT_BUCKETED;
            case VARIANT_BESIDE_NUMBER:
                return heldNumber(raw);
            case TEXT_BESIDE_NUMBER:
                return raw instanceof String ? spelledNumber((String) raw) : NOT_BUCKETED;
            default:
                return raw;
        }
    }

    /**
     * The text a VARIANT column's value compares as beside a text: a string member carried bare is its own text, an
     * exact number carried bare is compared as the VARIANT of its digits, and a VARIANT as the text it converts to.
     * The text is kept only when {@code =} itself finds it equal to the value.
     */
    private static Object comparedText(final Object raw) {
        if (raw instanceof String) {
            return raw;
        }
        final VariantValue variant;
        if (raw instanceof VariantValue) {
            variant = (VariantValue) raw;
        } else if (isExactNumber(raw)) {
            variant = VariantValue.of(String.valueOf(raw));
        } else {
            return NOT_BUCKETED;
        }
        try {
            final String text = textOf(variant);
            return text != null && ExpressionArithmetic.equals(text, variant) ? text : NOT_BUCKETED;
        } catch (final RuntimeException notRead) {
            return NOT_BUCKETED;
        }
    }

    /** The text a VARIANT presents to a text: a string's content, an XML element's XML, otherwise its conversion. */
    private static String textOf(final VariantValue variant) {
        final JsonNode node = variant.node();
        if (node.isTextual()) {
            return node.asText();
        }
        if (XmlVariants.isXmlElement(node)) {
            return XmlVariants.compactXml(node);
        }
        final String converted = VariantJsonText.stringConversionTextOf(variant);
        return converted != null ? converted : variant.text();
    }

    private static boolean isExactNumber(final Object raw) {
        return raw instanceof Long || raw instanceof Integer || raw instanceof Short || raw instanceof Byte
            || raw instanceof BigDecimal || raw instanceof BigInteger;
    }

    /**
     * The bucket of a VARIANT column's value beside a number: the number it holds, carried bare or in a VARIANT, by
     * its value; a string, a boolean, a JSON null, an array or an object apart from every number.
     */
    private static Object heldNumber(final Object raw) {
        if (raw instanceof Number) {
            return JoinOperator.bucketValue(raw);
        }
        if (raw instanceof String || raw instanceof Boolean) {
            return NO_NUMBER;
        }
        if (!(raw instanceof VariantValue)) {
            return NOT_BUCKETED;
        }
        final VariantValue variant = (VariantValue) raw;
        if (variant.isContainerValue()) {
            return NO_NUMBER;
        }
        final JsonNode node = variant.node();
        if (node == null || DecfloatTextNode.holds(node)) {
            return NOT_BUCKETED;
        }
        if (!node.isNumber()) {
            return NO_NUMBER;
        }
        return JoinOperator.bucketValue(node.isDouble() || node.isFloat()
            ? (Number) Double.valueOf(node.doubleValue()) : (Number) node.decimalValue());
    }

    /**
     * The bucket of a text beside a number: the value of a text written in plain digits — a sign, digits, and a point
     * among them — with blanks around it, which reads as a number wherever it is compared.
     */
    private static Object spelledNumber(final String text) {
        final String trimmed = text.trim();
        final int length = trimmed.length();
        if (length == 0 || length > LONGEST_PLAIN_NUMBER) {
            return NOT_BUCKETED;
        }
        int i = trimmed.charAt(0) == '+' || trimmed.charAt(0) == '-' ? 1 : 0;
        int digits = 0;
        boolean point = false;
        for (; i < length; i++) {
            final char c = trimmed.charAt(i);
            if (c >= '0' && c <= '9') {
                digits++;
            } else if (c == '.' && !point && digits > 0 && i + 1 < length) {
                point = true;
            } else {
                return NOT_BUCKETED;
            }
        }
        if (digits == 0) {
            return NOT_BUCKETED;
        }
        return JoinOperator.bucketValue(Double.valueOf(new BigDecimal(trimmed).doubleValue()));
    }
}
