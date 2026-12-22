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

package dev.frostlake.metastore.model;

/**
 * How far a stream's records and versions reached before a COMMIT captured its changes in it, so that a COMMIT that
 * does not complete takes them back.
 */
public final class StreamCapture {

    private final Stream stream;
    private final long records;
    private final int versions;

    StreamCapture(final Stream stream, final long records, final int versions) {
        this.stream = stream;
        this.records = records;
        this.versions = versions;
    }

    /** Drops what the stream captured since. */
    public void undo() {
        stream.dropCapturedPast(records, versions);
    }
}
