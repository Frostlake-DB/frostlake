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

/**
 * Which copy of its primary a secondary database's content in place was made of: the run of the primary's engine and
 * the copy's place among that run's copies, for as long as the database is the database it was.
 */
final class ReplicaIdentities {

    final Database database;
    /** The run of the primary's engine the content in place was copied from, and the copy's place among its copies. */
    final String sourceRun;
    final long sourceSequence;

    ReplicaIdentities(final Database database, final String sourceRun, final long sourceSequence) {
        this.database = database;
        this.sourceRun = sourceRun;
        this.sourceSequence = sourceSequence;
    }
}
