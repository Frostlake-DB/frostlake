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

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The content of an {@code aws-chunked} request body: chunks of {@code <size in hex>[;extensions]}, a line end, the
 * bytes and a line end, up to one of no bytes, then trailer lines. A body that ends before its last chunk is a
 * failure, not a shorter file.
 */
public final class AwsChunkedStream extends InputStream {

    private static final int LONGEST_LINE = 8192;

    private final InputStream body;
    private long left;
    private boolean begun;
    private boolean ended;

    /** @param body the body as sent */
    public AwsChunkedStream(final InputStream body) {
        this.body = body;
    }

    @Override
    public int read() throws IOException {
        final byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(final byte[] into, final int offset, final int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        if (left == 0 && !ended) {
            nextChunk();
        }
        if (ended) {
            return -1;
        }
        final int read = body.read(into, offset, (int) Math.min(length, left));
        if (read < 0) {
            throw new EOFException("The body ends inside a chunk");
        }
        left -= read;
        return read;
    }

    private void nextChunk() throws IOException {
        if (begun && !line().isEmpty()) {
            throw new IOException("A chunk does not end where its size says");
        }
        begun = true;
        final String head = line();
        final int extensions = head.indexOf(';');
        try {
            left = Long.parseLong((extensions < 0 ? head : head.substring(0, extensions)).trim(), 16);
        } catch (final NumberFormatException unreadable) {
            throw new IOException("A chunk's size cannot be read", unreadable);
        }
        if (left < 0) {
            throw new IOException("A chunk's size cannot be read");
        }
        if (left == 0) {
            ended = true;
            // The trailers are read so that the connection can be used again.
            while (!line().isEmpty()) {
                continue;
            }
        }
    }

    /** One line without its end; the body's end ends the trailers as an empty line does. */
    private String line() throws IOException {
        final StringBuilder line = new StringBuilder();
        for (int c = body.read(); c != '\n'; c = body.read()) {
            if (c < 0) {
                if (ended) {
                    return "";
                }
                throw new EOFException("The body ends inside a chunk");
            }
            if (line.length() >= LONGEST_LINE) {
                throw new IOException("A chunk's head is too long");
            }
            if (c != '\r') {
                line.append(new String(new byte[] {(byte) c}, StandardCharsets.ISO_8859_1));
            }
        }
        return line.toString();
    }
}
