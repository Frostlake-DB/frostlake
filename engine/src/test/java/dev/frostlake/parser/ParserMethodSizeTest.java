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

package dev.frostlake.parser;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

import org.junit.jupiter.api.Test;

/**
 * No method of the generated parser comes near the 65,535 bytes a method's code may take. A tool that rewrites
 * bytecode as it loads a class, a coverage agent for one, adds to every method, and refuses a class one of whose
 * methods no longer fits; a rule whose alternatives each repeat a long tail grows towards that with every form
 * added to it. Such a rule is to share the tail between its alternatives.
 */
public class ParserMethodSizeTest {

    /** The most code a method of the parser may hold, which leaves a rewriting tool half the limit again. */
    private static final int MOST_CODE = 40_000;

    private static final int CONSTANT_UTF8 = 1;
    private static final int CONSTANT_LONG = 5;
    private static final int CONSTANT_DOUBLE = 6;

    @Test
    public void noMethodOfTheParserNearsTheCodeLimit() throws IOException {
        try (InputStream in = FrostlakeParser.class.getResourceAsStream("FrostlakeParser.class")) {
            assertNotNull(in, "the parser's class file");
            final DataInputStream data = new DataInputStream(in);
            data.skipBytes(8);
            final String[] names = constantNames(data);
            data.skipBytes(6);
            data.skipBytes(2 * data.readUnsignedShort());
            final int fields = data.readUnsignedShort();
            for (int field = 0; field < fields; field++) {
                data.skipBytes(6);
                skipAttributes(data);
            }
            final int methods = data.readUnsignedShort();
            assertTrue(methods > 0, "the parser has methods");
            for (int method = 0; method < methods; method++) {
                data.skipBytes(2);
                final String name = names[data.readUnsignedShort()];
                data.skipBytes(2);
                final int attributes = data.readUnsignedShort();
                for (int attribute = 0; attribute < attributes; attribute++) {
                    final String attributeName = names[data.readUnsignedShort()];
                    final int length = data.readInt();
                    if ("Code".equals(attributeName)) {
                        data.skipBytes(4);
                        final int code = data.readInt();
                        assertTrue(code <= MOST_CODE, name + "() holds " + code + " bytes of code, over "
                            + MOST_CODE + ": share what its alternatives repeat");
                        skip(data, length - 8);
                    } else {
                        skip(data, length);
                    }
                }
            }
        }
    }

    /** The UTF-8 constants of the pool by their index, the other constants read past. */
    private static String[] constantNames(final DataInputStream data) throws IOException {
        final int count = data.readUnsignedShort();
        final String[] names = new String[count];
        int index = 1;
        while (index < count) {
            final int tag = data.readUnsignedByte();
            if (tag == CONSTANT_UTF8) {
                names[index] = data.readUTF();
            } else if (tag == CONSTANT_LONG || tag == CONSTANT_DOUBLE) {
                data.skipBytes(8);
                index++;
            } else {
                data.skipBytes(constantWidth(tag));
            }
            index++;
        }
        return names;
    }

    /** The bytes a constant of this tag takes after the tag. */
    private static int constantWidth(final int tag) {
        switch (tag) {
            case 7:
            case 8:
            case 16:
            case 19:
            case 20:
                return 2;
            case 15:
                return 3;
            default:
                return 4;
        }
    }

    private static void skipAttributes(final DataInputStream data) throws IOException {
        final int attributes = data.readUnsignedShort();
        for (int attribute = 0; attribute < attributes; attribute++) {
            data.skipBytes(2);
            skip(data, data.readInt());
        }
    }

    /** Reads past exactly this many bytes, which one call of skipBytes need not do. */
    private static void skip(final DataInputStream data, final int bytes) throws IOException {
        int left = bytes;
        while (left > 0) {
            final int skipped = data.skipBytes(left);
            if (skipped <= 0) {
                data.readByte();
                left--;
            } else {
                left -= skipped;
            }
        }
    }
}
