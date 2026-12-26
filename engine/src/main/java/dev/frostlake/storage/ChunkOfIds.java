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

package dev.frostlake.storage;

/** The identities of a chunk's rows: a chunk of a list of identities. */
final class ChunkOfIds {

    private final ChunkedIds ids;
    private final int chunk;

    ChunkOfIds(final ChunkedIds ids, final int chunk) {
        this.ids = ids;
        this.chunk = chunk;
    }

    /** Whether another list's chunk at a place holds the same identities. */
    boolean sameAs(final ChunkedIds other, final int at) {
        return ids.sameIn(chunk, other, at);
    }

    /** The identity of a row, by its position in the chunk. */
    long get(final int row) {
        return ids.getLong(chunk * ChunkedIds.CHUNK + row);
    }
}
