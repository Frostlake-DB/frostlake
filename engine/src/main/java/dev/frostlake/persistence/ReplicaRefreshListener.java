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


package dev.frostlake.persistence;

/**
 * What is told of the steps a copy of a database and a refresh of a secondary database take, each on the thread that
 * takes it and at a moment that thread holds nothing of the engine: for what observes them from outside.
 */
public interface ReplicaRefreshListener {

    /**
     * The engine was held, a database's objects and row lists were taken, and the engine was let go: the copy is
     * about to be made of them.
     *
     * @param database the primary database's stored name
     */
    void copyLooked(String database);

    /**
     * A secondary database's refreshed content stands built beside the database, which still holds what it held.
     *
     * @param database the secondary database's stored name
     */
    void built(String database);

    /**
     * The refreshed content took the secondary database's place.
     *
     * @param database the secondary database's stored name
     */
    void swapped(String database);
}
