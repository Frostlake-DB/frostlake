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

package dev.frostlake.task;

/**
 * What is told of a dynamic tables' sweep as it goes, on the sweep's thread: for a test that fixes what runs beside
 * the sweep.
 */
interface DynamicTableSweepListener {

    /**
     * A due table's scheduled refresh has ended, refreshed or failed, and the sweep still holds the engine as it
     * held it for the refresh.
     *
     * @param database the table's database
     * @param schema   the table's schema
     * @param table    the table's name
     */
    void refreshed(String database, String schema, String table);
}
