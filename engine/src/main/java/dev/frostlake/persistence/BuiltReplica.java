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

import dev.frostlake.metastore.model.Database;
import dev.frostlake.storage.TableStorage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A secondary database's content as a copy of its primary gives it, built beside the database that stands: schemas
 * no catalog holds yet and storage no name reaches yet. {@link DatabaseCopyApplier#swap} puts it in the standing
 * database's place.
 */
public final class BuiltReplica {

    final Database content;
    /** Each table's storage by the name it takes in the secondary database. */
    final Map<String, TableStorage> storages = new LinkedHashMap<String, TableStorage>();
    /** The identities the secondary's objects carry, by the primary's: kept from refresh to refresh. */
    final Map<String, String> identities = new LinkedHashMap<String, String>();
    long rowsShared;
    long rowsCopied;

    BuiltReplica(final Database content) {
        this.content = content;
    }

    /**
     * The storage of one of its tables.
     *
     * @param key the table's name in the secondary database, as storage is kept under it
     * @return the storage, or null
     */
    public TableStorage storageOf(final String key) {
        return storages.get(key);
    }

    /** The content, under the secondary database's name. */
    public Database content() {
        return content;
    }

    /** How many tables the content holds. */
    public int tableCount() {
        return storages.size();
    }

    /** How many rows it holds as the very row objects of the primary's tables. */
    public long rowsShared() {
        return rowsShared;
    }

    /** How many rows it holds as rows of its own, read from a stream. */
    public long rowsCopied() {
        return rowsCopied;
    }

    /** The identities its objects carry, by the primary's. */
    public Map<String, String> identities() {
        return identities;
    }
}
