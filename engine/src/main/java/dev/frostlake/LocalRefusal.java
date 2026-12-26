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
package dev.frostlake;

/**
 * What a statement that holds one database alone and shares the data does when it meets something else held: it
 * waits for nothing while it holds its database (a request that waits for that database may hold what it meets), so
 * it lets everything go, takes its database with all of the data alone, and runs again (see
 * {@link EngineScriptedLocks#aloneInDatabaseSharingData}).
 */
interface LocalRefusal {

    /**
     * The statement met a database or a table's rows held by another request: it holds its database and all of the
     * data alone from here on, and runs again. Never returns.
     */
    void refused();
}
