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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.AccountIdentity;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.persistence.HeldReplica;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** An account that is an engine of this process: its catalog answers, and the engine itself takes the copy. */
public final class InProcessReplicationPeer implements ReplicationPeer {

    private final DatabaseEngine engine;

    /**
     * @param engine the engine that is the account
     */
    public InProcessReplicationPeer(final DatabaseEngine engine) {
        this.engine = engine;
    }

    /** @return the engine that is the account */
    public DatabaseEngine engine() {
        return engine;
    }

    @Override
    public AccountIdentity identity() {
        return AccountIdentity.of(engine.getConfig());
    }

    @Override
    public void requirePrimary(final String databaseName, final AccountIdentity asking) {
        final Catalog catalog = engine.getCatalog();
        final AccountName account = AccountName.of(identity());
        if (!catalog.hasDatabaseExact(databaseName)) {
            throw ReplicationRefusals.primaryMissing(account, databaseName);
        }
        final Database database = catalog.databaseExact(databaseName);
        if (!database.isReplicationPrimary() || !allows(database, asking)) {
            throw ReplicationRefusals.notEnabled(account, databaseName, AccountName.of(asking));
        }
    }

    /** Whether a primary's replication is enabled to an account; its own account's is while any other's is. */
    private boolean allows(final Database database, final AccountIdentity asking) {
        final List<String> accounts = database.getReplicationAccounts();
        if (accounts.isEmpty()) {
            return false;
        }
        if (AccountName.of(identity()).names(asking)) {
            return true;
        }
        for (final String enabled : accounts) {
            if (AccountName.parse(enabled).names(asking)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public DatabaseCopy copyOf(final String databaseName, final AccountIdentity asking, final HeldReplica held) {
        requirePrimary(databaseName, asking);
        return engine.copyOfDatabase(databaseName);
    }

    @Override
    public List<Database> replicationDatabases() {
        final List<Database> taking = new ArrayList<>();
        for (final Database database : engine.getCatalog().readAllDatabases()) {
            if (database.isReplicationPrimary() || database.getReplicaOf() != null) {
                taking.add(database);
            }
        }
        sortByName(taking);
        return taking;
    }

    /**
     * Puts databases in the order of their names, in which a listing answers them.
     *
     * @param databases the databases
     */
    public static void sortByName(final List<Database> databases) {
        Collections.sort(databases, new Comparator<Database>() {
            @Override
            public int compare(final Database one, final Database other) {
                return one.getName().compareTo(other.getName());
            }
        });
    }
}
