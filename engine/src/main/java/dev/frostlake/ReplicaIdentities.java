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

import dev.frostlake.metastore.model.Database;
import dev.frostlake.persistence.TablePlace;
import dev.frostlake.storage.TableStorage;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/**
 * Which copy of its primary a secondary database's content in place was made of: the run of the primary's engine and
 * the copy's place among that run's copies, for as long as the database is the database it was.
 */
final class ReplicaIdentities {

    final Database database;
    /** The run of the primary's engine the content in place was copied from, and the copy's place among its copies. */
    final String sourceRun;
    final long sourceSequence;

    /** The primary's state the content was copied from, or null where its account did not tell. */
    final String sourceState;
    /** Who owned the database, and so everything in it, when the content was put in place. */
    final String owner;
    /** The storage of each table in place by the write mark the primary's had; one the database lets go goes. */
    final Map<Long, WeakReference<TableStorage>> storages = new HashMap<Long, WeakReference<TableStorage>>();

    /** Which table of the database holds the rows of each write mark. */
    final Map<Long, TablePlace> places = new HashMap<Long, TablePlace>();

    ReplicaIdentities(final Database database, final String sourceRun, final long sourceSequence,
                      final String sourceState, final String owner) {
        this.sourceState = sourceState;
        this.owner = owner;
        this.database = database;
        this.sourceRun = sourceRun;
        this.sourceSequence = sourceSequence;
    }
}
