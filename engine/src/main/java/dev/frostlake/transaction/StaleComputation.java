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
 * Ends a statement's computation where a table it read was written meanwhile (see {@link OptimisticWrite}): the
 * statement has dropped what it computed, holds the engine's data alone, and runs again from the place that runs a
 * statement again after it waited for a lock. Never seen by a caller.
 */
public final class StaleComputation extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** A stale computation. */
    public StaleComputation() {
        super("The statement computed over rows another statement changed meanwhile.", null, false, false);
    }
}
