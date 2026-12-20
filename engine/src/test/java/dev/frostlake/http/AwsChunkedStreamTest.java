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
package dev.frostlake.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@link AwsChunkedStream} reads a body's chunks, signed or not and with trailers or none, and refuses a cut one. */
public class AwsChunkedStreamTest {

    private static String content(final String body) throws IOException {
        return new String(new AwsChunkedStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)))
            .readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test
    public void theChunksJoin() throws IOException {
        assertEquals("hello world", content("5\r\nhello\r\n6;chunk-signature=ab\r\n world\r\n0\r\n\r\n"));
        assertEquals("0123456789abcdef", content("10\r\n0123456789abcdef\r\n0\r\nx-amz-checksum-crc32:AA==\r\n\r\n"));
        assertEquals("", content("0\r\n\r\n"));
    }

    @Test
    public void aCutOrMisshapenBodyFails() {
        for (final String body : new String[] {"", "5\r\nhel", "5\r\nhello\r\n", "5\r\nhelloX\r\n0\r\n\r\n",
            "zz\r\nhello\r\n0\r\n\r\n", "-5\r\nhello\r\n0\r\n\r\n"}) {
            assertThrows(IOException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    content(body);
                }
            }, body);
        }
    }
}
