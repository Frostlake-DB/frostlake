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

import java.nio.file.Path;

/** A staged file as it was while the engine was held: what it measured, and the copy taken of it where one was. */
final class StagedContent {

    private final Path file;
    private final long size;
    private final String digest;

    /**
     * @param file   the copy taken, or the staged file itself
     * @param size   the file's size
     * @param digest the digest the file was uploaded with, or null where none is known
     */
    StagedContent(final Path file, final long size, final String digest) {
        this.file = file;
        this.size = size;
        this.digest = digest;
    }

    Path file() {
        return file;
    }

    long size() {
        return size;
    }

    String digest() {
        return digest;
    }
}
