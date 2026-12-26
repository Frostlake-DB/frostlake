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
package dev.frostlake.executor.commands;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.AccountIdentity;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Share;
import dev.frostlake.replication.AccountName;
import dev.frostlake.replication.InProcessReplicationPeer;
import dev.frostlake.replication.ReplicationPeer;
import dev.frostlake.replication.ReplicationPeers;
import dev.frostlake.replication.ReplicationRefusals;

import java.util.Arrays;

/**
 * The share a CREATE DATABASE … FROM SHARE names. A share of an account this engine does not know is taken at its
 * word, as the primary of a secondary database is, unless {@code replication.unknownAccounts=refuse}: the database is
 * declared, listed with its share as its origin, read-only and empty. A share of an account that is an engine of this
 * process is looked for there, and as no engine reads another's objects the statement is then refused rather than
 * answered by a database that lacks what the share holds. The refusals' wording is the engine's own.
 */
final class SharedDatabases {

    private final Catalog catalog;
    private final QueryExecutor queryExecutor;

    /**
     * @param catalog       the catalog the database is made in
     * @param queryExecutor the executor, for the session's rights and the engine
     */
    SharedDatabases(final Catalog catalog, final QueryExecutor queryExecutor) {
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
    }

    /**
     * Judges the share, before anything is created.
     *
     * @param parts the share's name as written, canonical: an organization, an account and a share, or an account's
     *              locator and a share
     */
    void requireShare(final String[] parts) {
        AccountPrivileges.requireOnAccount(queryExecutor, catalog, Privilege.IMPORT_SHARE);
        if (parts.length < 2) {
            // The share's name is qualified with the name of the account that provides it (documented).
            throw new RuntimeException(SqlCompilationError.of("Share '" + parts[0]
                + "' is named with the account that provides it."));
        }
        if (parts.length > 3) {
            throw ReplicationRefusals.tooManyQualifiers(Arrays.copyOf(parts, parts.length - 1));
        }
        final DatabaseEngine engine = queryExecutor.getDatabaseEngine();
        if (engine == null || StatementClock.isReplay()) {
            return;
        }
        final AccountName account = AccountName.of(Arrays.copyOf(parts, parts.length - 1));
        final AccountIdentity own = AccountIdentity.of(queryExecutor.getEngineConfig());
        final ReplicationPeer peer = ReplicationPeers.find(account, engine);
        if (peer == null) {
            if (queryExecutor.getEngineConfig().refusesUnknownReplicationAccounts()) {
                throw ReplicationRefusals.unknownAccount(account);
            }
            return;
        }
        if (!(peer instanceof InProcessReplicationPeer)) {
            throw unread(account, parts[parts.length - 1]);
        }
        final Share share = ((InProcessReplicationPeer) peer).engine().getCatalog().getShares()
            .find(parts[parts.length - 1]);
        if (share == null || !account.names(own) && !reaches(share, own)) {
            throw new RuntimeException(SqlCompilationError.doesNotExistAsSpelled("Share",
                DropCommandHandler.shareName(account.spelled(), parts[parts.length - 1])));
        }
        if (account.names(own)) {
            throw new RuntimeException(SqlCompilationError.of(
                "A database cannot be created from a share of the same account."));
        }
        throw unread(account, share.getName());
    }

    private static boolean reaches(final Share share, final AccountIdentity account) {
        for (final String named : share.getAccounts()) {
            if (AccountName.parse(named).names(account)) {
                return true;
            }
        }
        return false;
    }

    private static RuntimeException unread(final AccountName account, final String share) {
        return new RuntimeException(SqlCompilationError.of("Frostlake does not read the objects of share "
            + DropCommandHandler.shareName(account.spelled(), share)
            + ": a database cannot be created from the share of an account it reaches."));
    }
}
