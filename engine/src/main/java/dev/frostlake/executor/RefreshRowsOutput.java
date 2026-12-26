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

import dev.frostlake.persistence.RefreshRowsFiles;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;

/**
 * Takes what a refresh of a dynamic table changed on its way to the write-ahead log: a small change is held in memory
 * and goes into the refresh's record, a larger one goes on to a file beside the log.
 */
final class RefreshRowsOutput extends OutputStream {

    /** The most bytes a record holds of a refresh's rows. */
    static final int IN_RECORD = 64 * 1024;
    private static final int BUFFER = 1 << 16;

    private final RefreshRowsFiles files;
    private final ByteArrayOutputStream held = new ByteArrayOutputStream();
    private Path file;
    private FileOutputStream out;

    RefreshRowsOutput(final RefreshRowsFiles files) {
        this.files = files;
    }

    @Override
    public void write(final int one) throws IOException {
        held.write(one);
        spill(false);
    }

    @Override
    public void write(final byte[] bytes, final int from, final int length) throws IOException {
        held.write(bytes, from, length);
        spill(false);
    }

    private void spill(final boolean all) throws IOException {
        if (out == null && held.size() > IN_RECORD) {
            file = files.begin();
            out = new FileOutputStream(file.toFile());
        }
        if (out != null && (all || held.size() >= BUFFER)) {
            held.writeTo(out);
            held.reset();
        }
    }

    /** Everything is written: a file is forced to disk. */
    void finish() throws IOException {
        if (out != null) {
            spill(true);
            final FileOutputStream whole = out;
            out = null;
            RefreshRowsFiles.finish(whole);
        }
    }

    /** The bytes a record is to hold, or null where they are in {@link #file}. */
    byte[] inRecord() {
        return file == null ? held.toByteArray() : null;
    }

    /** The file that holds the bytes, or null where a record is to hold them. */
    Path file() {
        return file;
    }

    /** Lets a file go: the refresh is not logged. */
    void discard() {
        if (out != null) {
            try {
                out.close();
            } catch (final IOException unclosed) {
                // The file goes either way.
                out = null;
            }
            out = null;
        }
        if (file != null) {
            files.discard(file);
        }
    }
}
