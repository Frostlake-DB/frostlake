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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The rows of a frame as bytes. A text, a number, a date or a time is written in a form of its own; any other value - a
 * document, a binary, a vector, a time with a zone - as Java serializes it, all of a frame's in one stream behind the
 * rows, so that what they share is written once. A long text that is the very object a row before held in the frame is
 * named rather than written again.
 */
final class RowValues {

    private static final int NULL = 0;
    private static final int ASCII = 1;
    private static final int UTF8 = 2;
    private static final int CHARS = 3;
    private static final int SAME_TEXT = 4;
    private static final int LONG = 5;
    private static final int INTEGER = 6;
    private static final int DOUBLE = 7;
    private static final int TRUE = 8;
    private static final int FALSE = 9;
    private static final int DECIMAL = 10;
    private static final int BIG_DECIMAL = 11;
    private static final int DATE = 12;
    private static final int DATE_TIME = 13;
    private static final int TIME = 14;
    private static final int OBJECT = 15;

    /** The shortest text looked for among those before it. */
    private static final int SHARED_FROM = 32;
    private static final int SHARED_PLACES = 256;

    private byte[] bytes = new byte[1 << 16];
    private int used;
    private int count;
    private final String[] texts = new String[SHARED_PLACES];
    private final int[] textNumbers = new int[SHARED_PLACES];
    private int textCount;
    private final List<Object> objects = new ArrayList<Object>();

    /** How many rows were added since the last {@link #finish}. */
    int count() {
        return count;
    }

    /** About how many bytes they take. */
    int size() {
        return used;
    }

    /**
     * Adds a row.
     *
     * @param row the row
     * @param id  its identity
     */
    void add(final Row row, final long id) {
        putLong(id);
        putInt(row.size());
        for (int i = 0; i < row.size(); i++) {
            add(row.getValue(i));
        }
        count++;
    }

    /**
     * The frame's bytes, after which another begins.
     *
     * @return the bytes: the rows, the values Java serialized behind them, and how many bytes those are
     * @throws IOException when a value does not serialize
     */
    byte[] finish() throws IOException {
        int behind = 0;
        if (!objects.isEmpty()) {
            final ByteArrayOutputStream held = new ByteArrayOutputStream();
            try (ObjectOutputStream out = new ObjectOutputStream(held)) {
                for (final Object value : objects) {
                    out.writeObject(value);
                }
            }
            putRaw(held.toByteArray());
            behind = held.size();
        }
        putInt(behind);
        final byte[] frame = Arrays.copyOf(bytes, used);
        used = 0;
        count = 0;
        textCount = 0;
        Arrays.fill(texts, null);
        objects.clear();
        return frame;
    }

    private void add(final Object value) {
        if (value == null) {
            put(NULL);
        } else if (value instanceof String) {
            addText((String) value);
        } else if (value.getClass() == Long.class) {
            put(LONG);
            putLong(((Long) value).longValue());
        } else if (value.getClass() == BigDecimal.class) {
            addDecimal((BigDecimal) value);
        } else if (value.getClass() == Integer.class) {
            put(INTEGER);
            putInt(((Integer) value).intValue());
        } else if (value.getClass() == Double.class) {
            put(DOUBLE);
            putLong(Double.doubleToRawLongBits(((Double) value).doubleValue()));
        } else if (value.getClass() == Boolean.class) {
            put(((Boolean) value).booleanValue() ? TRUE : FALSE);
        } else if (value.getClass() == LocalDate.class) {
            put(DATE);
            putLong(((LocalDate) value).toEpochDay());
        } else if (value.getClass() == LocalDateTime.class) {
            put(DATE_TIME);
            putLong(((LocalDateTime) value).toLocalDate().toEpochDay());
            putLong(((LocalDateTime) value).toLocalTime().toNanoOfDay());
        } else if (value.getClass() == LocalTime.class) {
            put(TIME);
            putLong(((LocalTime) value).toNanoOfDay());
        } else {
            put(OBJECT);
            objects.add(value);
        }
    }

    private void addDecimal(final BigDecimal value) {
        final BigInteger unscaled = value.unscaledValue();
        if (unscaled.bitLength() < Long.SIZE) {
            put(DECIMAL);
            putInt(value.scale());
            putLong(unscaled.longValue());
        } else {
            final byte[] whole = unscaled.toByteArray();
            put(BIG_DECIMAL);
            putInt(value.scale());
            putInt(whole.length);
            putRaw(whole);
        }
    }

    private void addText(final String text) {
        final int length = text.length();
        if (length >= SHARED_FROM) {
            final int at = (length * 31 + text.charAt(length / 2) * 7 + text.charAt(length - 1)) % SHARED_PLACES;
            if (texts[at] == text) {
                put(SAME_TEXT);
                putInt(textNumbers[at]);
                return;
            }
            texts[at] = text;
            textNumbers[at] = textCount++;
        }
        final int start = used;
        put(ASCII);
        putInt(length);
        need(length);
        for (int i = 0; i < length; i++) {
            final char c = text.charAt(i);
            if (c >= 0x80) {
                used = start;
                addWideText(text);
                return;
            }
            bytes[used++] = (byte) c;
        }
    }

    /** A text of other than ASCII characters; one that may hold half a surrogate pair keeps its very characters. */
    private void addWideText(final String text) {
        boolean pairs = false;
        for (int i = 0; i < text.length() && !pairs; i++) {
            pairs = Character.isSurrogate(text.charAt(i));
        }
        if (pairs) {
            put(CHARS);
            putInt(text.length());
            for (int i = 0; i < text.length(); i++) {
                put(text.charAt(i) >>> 8);
                put(text.charAt(i));
            }
            return;
        }
        final byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
        put(UTF8);
        putInt(encoded.length);
        putRaw(encoded);
    }

    private void need(final int more) {
        if (bytes.length - used < more) {
            bytes = Arrays.copyOf(bytes, Math.max(Math.addExact(used, more), (int) Math.min(Integer.MAX_VALUE - 8L,
                bytes.length * 2L)));
        }
    }

    private void put(final int one) {
        need(1);
        bytes[used++] = (byte) one;
    }

    private void putInt(final int value) {
        need(Integer.BYTES);
        bytes[used++] = (byte) (value >>> 24);
        bytes[used++] = (byte) (value >>> 16);
        bytes[used++] = (byte) (value >>> 8);
        bytes[used++] = (byte) value;
    }

    private void putLong(final long value) {
        putInt((int) (value >>> 32));
        putInt((int) value);
    }

    private void putRaw(final byte[] raw) {
        need(raw.length);
        System.arraycopy(raw, 0, bytes, used, raw.length);
        used += raw.length;
    }

    /**
     * Reads a frame back.
     *
     * @param frame its bytes
     * @param rows  how many rows it holds
     * @param ids   takes each row's identity
     * @return the rows
     * @throws IOException when the bytes are none this version writes
     */
    static Row[] read(final byte[] frame, final int rows, final long[] ids) throws IOException {
        try {
            final ByteBuffer in = ByteBuffer.wrap(frame);
            final int behind = in.getInt(frame.length - Integer.BYTES);
            final Row[] read = new Row[rows];
            final List<String> texts = new ArrayList<String>();
            try (ObjectInputStream objects = behind == 0 ? null : new SavedObjectStream(
                    new ByteArrayInputStream(frame, frame.length - Integer.BYTES - behind, behind))) {
                for (int r = 0; r < rows; r++) {
                    ids[r] = in.getLong();
                    final Object[] values = new Object[in.getInt()];
                    for (int i = 0; i < values.length; i++) {
                        values[i] = value(in, texts, objects);
                    }
                    read[r] = Row.of(Arrays.asList(values));
                }
            }
            if (in.position() != frame.length - Integer.BYTES - behind) {
                throw new IOException("its rows end at byte " + in.position() + " of " + frame.length);
            }
            return read;
        } catch (final RuntimeException | ClassNotFoundException unreadable) {
            throw new IOException("its rows cannot be read: " + unreadable, unreadable);
        }
    }

    private static Object value(final ByteBuffer in, final List<String> texts, final ObjectInputStream objects)
            throws IOException, ClassNotFoundException {
        final int kind = in.get();
        switch (kind) {
            case NULL:
                return null;
            case ASCII:
                return kept(new String(raw(in), StandardCharsets.ISO_8859_1), texts);
            case UTF8:
                return kept(new String(raw(in), StandardCharsets.UTF_8), texts);
            case CHARS:
                final char[] chars = new char[in.getInt()];
                for (int i = 0; i < chars.length; i++) {
                    chars[i] = in.getChar();
                }
                return kept(new String(chars), texts);
            case SAME_TEXT:
                return texts.get(in.getInt());
            case LONG:
                return Long.valueOf(in.getLong());
            case INTEGER:
                return Integer.valueOf(in.getInt());
            case DOUBLE:
                return Double.valueOf(Double.longBitsToDouble(in.getLong()));
            case TRUE:
                return Boolean.TRUE;
            case FALSE:
                return Boolean.FALSE;
            case DECIMAL:
                final int scale = in.getInt();
                return BigDecimal.valueOf(in.getLong(), scale);
            case BIG_DECIMAL:
                final int bigScale = in.getInt();
                return new BigDecimal(new BigInteger(raw(in)), bigScale);
            case DATE:
                return LocalDate.ofEpochDay(in.getLong());
            case DATE_TIME:
                final LocalDate day = LocalDate.ofEpochDay(in.getLong());
                return LocalDateTime.of(day, LocalTime.ofNanoOfDay(in.getLong()));
            case TIME:
                return LocalTime.ofNanoOfDay(in.getLong());
            case OBJECT:
                return objects.readObject();
            default:
                throw new IOException("it holds a value of kind " + kind + ", which this version does not know");
        }
    }

    private static String kept(final String text, final List<String> texts) {
        if (text.length() >= SHARED_FROM) {
            texts.add(text);
        }
        return text;
    }

    private static byte[] raw(final ByteBuffer in) {
        final byte[] raw = new byte[in.getInt()];
        in.get(raw);
        return raw;
    }
}
