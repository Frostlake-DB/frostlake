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
import java.util.Map;
import java.util.TreeMap;

/** A file being uploaded in parts: the metadata it began with, and the parts received, by number. */
final class StageUpload {

    private final String name;
    private final Map<String, String> metadata;
    private final TreeMap<Integer, Path> parts = new TreeMap<Integer, Path>();

    /**
     * @param name     the file's name under the PUT's target
     * @param metadata the object's metadata
     */
    StageUpload(final String name, final Map<String, String> metadata) {
        this.name = name;
        this.metadata = metadata;
    }

    String name() {
        return name;
    }

    Map<String, String> metadata() {
        return metadata;
    }

    /** Keeps a part: the one it replaces, or null. */
    synchronized Path keep(final int number, final Path received) {
        return parts.put(Integer.valueOf(number), received);
    }

    /** The parts received, in order. */
    synchronized TreeMap<Integer, Path> parts() {
        return new TreeMap<Integer, Path>(parts);
    }
}
