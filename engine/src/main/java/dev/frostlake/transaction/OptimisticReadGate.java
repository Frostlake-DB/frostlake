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
package dev.frostlake.transaction;

/**
 * How a query that reads without holding the engine's data comes to hold it (see {@link OptimisticRead}): the
 * engine's front end hands one to each such request.
 */
public interface OptimisticReadGate {

    /** Shares the engine's data with the other requests that read, so that no statement applies its changes. */
    void holdData();

    /**
     * Whether the request holds the engine's data.
     *
     * @return true once {@link #holdData} has run
     */
    boolean holdsData();
}
