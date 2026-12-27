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
package dev.frostlake.replication;

import dev.frostlake.config.AccountIdentity;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.persistence.HeldReplica;

import java.util.List;

/**
 * Another account as a secondary database's account reaches it: the account that holds the primary. A peer answers
 * whether it holds a primary an account may replicate, and hands that account a copy of it.
 */
public interface ReplicationPeer {

    /** @return who the peer is */
    AccountIdentity identity();

    /**
     * Refuses unless the peer holds the database, the database is a primary and replication is enabled to the asking
     * account.
     *
     * @param databaseName the primary's stored name
     * @param asking       the account that asks
     */
    void requirePrimary(String databaseName, AccountIdentity asking);

    /**
     * A copy of a primary's state for the asking account, refused as {@link #requirePrimary} refuses.
     *
     * @param databaseName the primary's stored name
     * @param asking       the account that asks
     * @param held         what the asking account holds of the primary from its last refresh, or null
     * @return the copy, or null where the primary stands as it stood when what is held was copied
     */
    DatabaseCopy copyOf(String databaseName, AccountIdentity asking, HeldReplica held);

    /**
     * The peer's databases that take part in replication, for a listing: its primaries and its secondaries.
     *
     * @return the databases, or an empty list where the peer cannot be read
     */
    List<Database> replicationDatabases();
}
