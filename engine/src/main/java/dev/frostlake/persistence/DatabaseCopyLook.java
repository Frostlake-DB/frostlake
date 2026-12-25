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

import dev.frostlake.storage.TableRowsState;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What {@link DatabaseCopyTaker#look} takes of a database while the engine stands still: its objects, each table's
 * rows as a list that never changes, and what only the standing catalog tells of the references that leave the
 * database. Everything that takes long is done from it afterwards, holding nothing.
 */
public final class DatabaseCopyLook {

    final String database;
    final Instant takenAt;
    /** The look's place among the looks of this run of the engine, drawn while the engine is held. */
    long sequence;
    DatabaseSnapshot snapshot;
    /** Each table's rows by {@link #key}; a permanent table a temporary one hides is under {@link #hiddenRows}. */
    final Map<String, TableRowsState> rows = new LinkedHashMap<String, TableRowsState>();
    final Map<String, TableRowsState> hiddenRows = new LinkedHashMap<String, TableRowsState>();
    final Map<String, Long> writeMarks = new LinkedHashMap<String, Long>();
    final Map<String, Long> hiddenWriteMarks = new LinkedHashMap<String, Long>();
    /** The tables of kinds that do not replicate and that a snapshot does not tell apart, by {@link #key}. */
    final Set<String> unreplicatedTables = new HashSet<String>();
    /** The identities of the tags that live in other databases. */
    final Set<String> tagsElsewhere = new HashSet<String>();
    /** The references out of the database only the catalog tells: each a referred entity and who refers to it. */
    final List<String[]> dangling = new ArrayList<String[]>();

    DatabaseCopyLook(final String database, final Instant takenAt) {
        this.database = database;
        this.takenAt = takenAt;
    }

    static String key(final String schema, final String table) {
        return schema + '\u0000' + table;
    }
}
