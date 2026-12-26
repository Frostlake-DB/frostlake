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

import dev.frostlake.executor.DynamicTableBesideListener;

/** Does something at the moment a refresh that computed with the engine let go is about to be published. */
abstract class PublishingWatch implements DynamicTableBesideListener {

    /** The refresh is computed and written out for the log, the engine is held again, nothing is published yet. */
    abstract void beforePublication();

    @Override
    public void computing(final String database, final String schema, final String table) {
        // Nothing to do while it computes.
    }

    @Override
    public void waiting(final String database, final String schema, final String table) {
        // Nothing to do while it waits.
    }

    @Override
    public void published(final String database, final String schema, final String table) {
        beforePublication();
    }

    @Override
    public void discarded(final String database, final String schema, final String table, final String why) {
        throw new AssertionError("the refresh of " + table + " was discarded: " + why);
    }
}
