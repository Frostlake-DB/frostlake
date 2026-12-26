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

package dev.frostlake.http.streaming;

import java.util.concurrent.ConcurrentHashMap;

/**
 * The pipes the endpoint's requests last found, by the names requests address them with. A request reads its rows
 * for the pipe kept here before it waits for the engine, and looks the pipe up again under what its load holds: what
 * is kept is only ever what a request expects to find, never what it loads by unlooked (see {@link StreamingEntry}).
 * So nothing has to tell a pipe kept here that it changed, and a pipe kept for one role is as good an expectation
 * for a request under another.
 */
public final class StreamingPipes {

    /** How many pipes are kept at most: past it all are let go, and found again as they are next written to. */
    static final int KEPT = 4096;

    private final ConcurrentHashMap<String, StreamingPipe> found = new ConcurrentHashMap<String, StreamingPipe>();

    /**
     * What a pipe is kept under.
     *
     * @param database the database, as the catalog spells it
     * @param schema   the schema
     * @param pipe     the pipe
     * @return the key
     */
    public static String key(final String database, final String schema, final String pipe) {
        return database + '\u0000' + schema + '\u0000' + pipe;
    }

    /**
     * The pipe a request last found under a key.
     *
     * @param key the key
     * @return the pipe, or null where none is kept
     */
    public StreamingPipe expected(final String key) {
        return found.get(key);
    }

    /**
     * Keeps the pipe a request found.
     *
     * @param key  the key
     * @param pipe the pipe
     */
    public void keep(final String key, final StreamingPipe pipe) {
        if (found.size() >= KEPT && !found.containsKey(key)) {
            found.clear();
        }
        found.put(key, pipe);
    }

    /**
     * Lets go of a pipe a request no longer found.
     *
     * @param key the key
     */
    public void forget(final String key) {
        found.remove(key);
    }
}
