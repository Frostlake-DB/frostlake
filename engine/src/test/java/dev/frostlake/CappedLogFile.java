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

package dev.frostlake;

import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;

/** A file written from its beginning, and from its beginning again where a write would take it past its size. */
final class CappedLogFile extends OutputStream {

    private final RandomAccessFile file;
    private final long mostBytes;

    CappedLogFile(final String path, final long mostBytes) throws IOException {
        this.file = new RandomAccessFile(path, "rw");
        this.mostBytes = mostBytes;
        file.setLength(0);
    }

    @Override
    public synchronized void write(final byte[] bytes, final int from, final int count) throws IOException {
        if (file.getFilePointer() + count > mostBytes) {
            file.setLength(0);
            file.seek(0);
        }
        file.write(bytes, from, count);
    }

    @Override
    public void write(final int one) throws IOException {
        write(new byte[] {(byte) one}, 0, 1);
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
