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

import dev.frostlake.functions.scalar.semistructured.ComputedArrayNode;
import dev.frostlake.values.BinaryValue;
import dev.frostlake.values.CompactNodes;
import dev.frostlake.values.GeoValue;
import dev.frostlake.values.VariantUndefined;
import dev.frostlake.values.VariantValue;
import dev.frostlake.values.VectorValue;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.temporal.Temporal;
import java.util.Collection;
import java.util.Map;

/**
 * About how many bytes of the heap a value takes, for a statement's memory budget (see {@link QueryMemory}). A long
 * container is read by members spread over it, so asking costs little however large the value is. An array whose
 * elements are made as they are read - a range, a run of holes - takes nothing for them.
 */
final class HeldBytes {

    /** Whether the machine's references are compressed, as they are in every heap of less than 32 GB. */
    private static final boolean COMPRESSED = Runtime.getRuntime().maxMemory() < 32L * 1024 * 1024 * 1024;
    /** A reference to a row or a value. */
    static final long REFERENCE = COMPRESSED ? 4 : 8;
    /** A row and the array of its values, before the values. */
    private static final long ROW = COMPRESSED ? 34 : 48;
    /** An entry of a hash set or map, before its key and its value. */
    static final long ENTRY = COMPRESSED ? 38 : 60;
    /** The text from which on a value is counted each time it is met rather than by a sample. */
    static final int LARGE_TEXT = 128;

    private static final long TEXT = 44;
    private static final long NUMBER = 16;
    private static final long DECIMAL = 40;
    private static final long TIME = 72;
    /** The members of one container that stand for all of them. */
    private static final int SAMPLE = 32;
    /** The members of one value that are read. */
    private static final int READ_AT_MOST = 1024;
    /** The characters of a text that tell whether any of it is outside Latin-1. */
    private static final int PROBES = 32;

    private int read;

    private HeldBytes() {
    }

    /**
     * A row of this many values and its place in a list, without the values.
     *
     * @param width how many values
     * @return the bytes, about
     */
    static long ofRow(final int width) {
        return ROW + REFERENCE + REFERENCE * width;
    }

    /**
     * Whether a value may be large by itself, and so is counted each time one is made: a longer text, a binary, a
     * semi-structured value, a collection.
     *
     * @param value the value
     * @return false for a number, a time, a boolean and a short text
     */
    static boolean mayBeLarge(final Object value) {
        if (value instanceof String) {
            return ((String) value).length() >= LARGE_TEXT;
        }
        return value != null && !(value instanceof Number) && !(value instanceof Boolean)
            && !(value instanceof Temporal);
    }

    /**
     * The bytes a value holds.
     *
     * @param value the value, or null
     * @return the bytes, about
     */
    static long of(final Object value) {
        return value == null || value instanceof Boolean ? 0 : new HeldBytes().bytesOf(value);
    }

    /**
     * The bytes of a value an expression has just made on its way to another, told from the first members of a
     * semi-structured one: it is counted in full where it is kept.
     *
     * @param value the value, or null
     * @return the bytes, or 0 for a value too small to matter by itself
     */
    static long ofPassing(final Object value) {
        if (value instanceof String) {
            return ((String) value).length() < READ_AT_MOST ? 0 : ofText((String) value);
        }
        if (value instanceof VariantValue) {
            final HeldBytes passing = new HeldBytes();
            passing.read = READ_AT_MOST - SAMPLE;
            final long bytes = passing.bytesOf(value);
            return bytes < READ_AT_MOST ? 0 : bytes;
        }
        return value instanceof BinaryValue || value instanceof byte[] ? of(value) : 0;
    }

    private long bytesOf(final Object value) {
        if (value == null || value instanceof Boolean) {
            return 0;
        }
        if (value instanceof String) {
            return ofText((String) value);
        }
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).precision() > 18 ? 2 * DECIMAL : DECIMAL;
        }
        if (value instanceof BigInteger) {
            return 2 * DECIMAL;
        }
        if (value instanceof Number) {
            // A small whole number is one the machine holds ready.
            return value instanceof Long && ((Long) value).longValue() >= -128 && ((Long) value).longValue() < 128
                ? 0 : NUMBER;
        }
        if (value instanceof VariantValue) {
            final VariantValue variant = (VariantValue) value;
            final String text = variant.heldText();
            return 40 + (text == null ? 0 : ofText(text)) + ofTree(variant.heldNode());
        }
        if (value instanceof byte[]) {
            return 16 + ((byte[]) value).length;
        }
        if (value instanceof BinaryValue) {
            return 32 + ((BinaryValue) value).length();
        }
        if (value instanceof VectorValue) {
            return 40 + 8L * ((VectorValue) value).dimension();
        }
        if (value instanceof GeoValue) {
            return 24 + ofText(((GeoValue) value).geoJson());
        }
        if (value instanceof Collection) {
            return ofCollection((Collection<?>) value);
        }
        if (value instanceof Map) {
            return 48 + ((Map<?, ?>) value).size() * (ENTRY + 2 * TEXT);
        }
        return TIME;
    }

    private long ofCollection(final Collection<?> values) {
        final int size = values.size();
        long sampled = 0;
        int taken = 0;
        for (final Object member : values) {
            if (taken == SAMPLE || read++ > READ_AT_MOST) {
                break;
            }
            sampled += bytesOf(member);
            taken++;
        }
        return 48 + REFERENCE * size + (taken == 0 ? 0 : sampled / taken * size);
    }

    /** A text's bytes: one for each character, or two where any character is outside Latin-1. */
    static long ofText(final String text) {
        final int length = text.length();
        final int step = Math.max(1, length / PROBES);
        for (int i = 0; i < length; i += step) {
            if (text.charAt(i) > 0xFF) {
                return TEXT + 2L * length;
            }
        }
        return TEXT + length;
    }

    private long ofTree(final JsonNode node) {
        read++;
        if (node == null || node.isNull() || node.isBoolean() || VariantUndefined.isUndefined(node)) {
            return 0;
        }
        if (node.isArray()) {
            return ofArray(node);
        }
        if (node.isObject()) {
            final int size = node.size();
            final long member = CompactNodes.isShaped(node) ? REFERENCE : ENTRY + REFERENCE;
            long sampled = 0;
            int taken = 0;
            for (final Map.Entry<String, JsonNode> entry : node.properties()) {
                if (taken == SAMPLE || read > READ_AT_MOST) {
                    break;
                }
                sampled += ofTree(entry.getValue());
                taken++;
            }
            return 40 + member * size + (taken == 0 ? NUMBER * size : sampled / taken * size);
        }
        return node.isString() ? NUMBER + ofText(node.stringValue()) : 2 * NUMBER;
    }

    private long ofArray(final JsonNode array) {
        final int size = array.size();
        if (size == 0) {
            return 64;
        }
        if (array instanceof ComputedArrayNode) {
            final int held = ((ComputedArrayNode) array).heldElements();
            return 64 + (held == 0 ? 0 : held * (REFERENCE + ofTree(array.get(0)) + ofTree(array.get(size - 1))));
        }
        final int step = Math.max(1, size / SAMPLE);
        long sampled = 0;
        int taken = 0;
        int holes = 0;
        for (int i = 0; i < size && read <= READ_AT_MOST; i += step) {
            final JsonNode element = array.get(i);
            if (VariantUndefined.isUndefined(element)) {
                holes++;
            }
            sampled += ofTree(element);
            taken++;
        }
        if (taken == 0) {
            return 64 + (REFERENCE + NUMBER) * size;
        }
        return 64 + REFERENCE * (size - (long) size * holes / taken) + sampled / taken * size;
    }
}
