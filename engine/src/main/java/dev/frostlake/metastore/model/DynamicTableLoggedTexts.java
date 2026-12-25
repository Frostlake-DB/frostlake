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
 * The texts the last write-ahead log record of a dynamic table's refresh told of the table - the definitions its query
 * read and the session parameters it ran under - and the checkpoint the record followed. A record that would tell the
 * same texts after the same checkpoint says so instead: they are longer than most of what a refresh changes.
 */
public final class DynamicTableLoggedTexts {

    private final long checkpoint;
    private final String definitions;
    private final String session;

    /**
     * @param checkpoint  the number of the checkpoint the record followed
     * @param definitions the definitions it told, or null
     * @param session     the session parameters it told, or null
     */
    public DynamicTableLoggedTexts(final long checkpoint, final String definitions, final String session) {
        this.checkpoint = checkpoint;
        this.definitions = definitions;
        this.session = session;
    }

    /** The number of the checkpoint the record followed: the log holds the record while there is none later. */
    public long checkpoint() {
        return checkpoint;
    }

    /** The definitions the record told, or null. */
    public String definitions() {
        return definitions;
    }

    /** The session parameters the record told, or null. */
    public String session() {
        return session;
    }
}
