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

/**
 * Told of the refreshes of dynamic tables that compute with the engine let go (see
 * {@link QueryExecutor#listenToRefreshesBeside}): what an embedding program or a test follows them by.
 */
public interface DynamicTableBesideListener {

    /**
     * A refresh has taken the rows it computes from and let the engine go: it computes next, on the calling thread,
     * which holds nothing of the engine. Other sessions' statements run until this returns and the computation ends.
     * Told as well of a refresh by the whole query that lets the engine go to write out what it computed holding it,
     * for the write-ahead log.
     *
     * @param database the table's database
     * @param schema   its schema
     * @param table    its name
     */
    void computing(String database, String schema, String table);

    /**
     * A refresh met another refresh of the table that computes with the engine let go: it lets the engine go in
     * turn and waits for that computation to end, then looks at the table as that refresh left it.
     *
     * @param database the table's database
     * @param schema   its schema
     * @param table    its name
     */
    void waiting(String database, String schema, String table);

    /**
     * The refresh holds the engine again and what it computed is put in place as computed.
     *
     * @param database the table's database
     * @param schema   its schema
     * @param table    its name
     */
    void published(String database, String schema, String table);

    /**
     * The refresh holds the engine again and what it computed is discarded: the refresh is looked at again.
     *
     * @param database the table's database
     * @param schema   its schema
     * @param table    its name
     * @param why      what no longer stood, or how the computation failed
     */
    void discarded(String database, String schema, String table, String why);
}
