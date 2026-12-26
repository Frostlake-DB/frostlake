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
package dev.frostlake.metastore;

/**
 * What a request holds of the databases it reads, where requests of an engine run beside each other (see
 * {@link DatabaseReads}): it comes to share a database as it first reaches it.
 */
public interface DatabaseReader {

    /**
     * The calling thread is about to read a database's part of the catalog.
     *
     * @param database the database's name, as the caller names it
     */
    void reading(String database);

    /**
     * Whether a database's part of the catalog stands still for the request: it shares the database, or holds it or
     * everything alone.
     *
     * @param database the database's name
     * @return true when no other request changes it meanwhile
     */
    boolean holds(String database);
}
