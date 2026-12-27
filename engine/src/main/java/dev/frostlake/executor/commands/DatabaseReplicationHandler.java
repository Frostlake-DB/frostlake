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
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.SystemDatabase;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.UnmodelledKindWords;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.persistence.HeldReplica;
import dev.frostlake.replication.AccountName;
import dev.frostlake.replication.InProcessReplicationPeer;
import dev.frostlake.replication.ReplicationPeer;
import dev.frostlake.replication.ReplicationPeers;
import dev.frostlake.replication.ReplicationRefusals;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.storage.Row;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Database replication between accounts, as the statements of a database declare it.
 *
 * <p>{@code ALTER DATABASE … ENABLE REPLICATION TO ACCOUNTS} makes a database of this account a primary and names
 * the accounts a replica of it may be created and refreshed in; {@code DISABLE REPLICATION} takes accounts away, all
 * of them where it names none, and the database stays a primary. {@code ENABLE | DISABLE FAILOVER} keep the accounts
 * a replica may be promoted in the same way; nothing is ever promoted, and {@code ALTER DATABASE … PRIMARY} is
 * refused. An account is {@code organization.account}, or an account's locator alone.
 *
 * <p>{@code CREATE DATABASE … AS REPLICA OF} makes a secondary database of a primary another account holds - or
 * this one: a database may be replicated within its account - and {@code ALTER DATABASE … REFRESH} asks that
 * account for a copy of the primary and puts it in the secondary's place. The account is found through
 * {@link ReplicationPeers}. One the engine knows no peer for is taken at its word unless
 * {@code replication.unknownAccounts=refuse}: the accounts are kept and the secondary declared, and only a refresh,
 * which needs the primary, is refused.
 *
 * <p>Only an administrator of the account enables and disables replication and failover and creates a secondary
 * database; a refresh asks for OWNERSHIP of the secondary database (documented).
 */
public final class DatabaseReplicationHandler {

    private final Catalog catalog;
    private final QueryExecutor queryExecutor;

    /**
     * @param catalog       the catalog holding the account's databases
     * @param queryExecutor the executor, for the session's rights and the engine
     */
    public DatabaseReplicationHandler(final Catalog catalog, final QueryExecutor queryExecutor) {
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
    }

    /**
     * @param action an ALTER DATABASE's action
     * @return whether it is one of replication's: ENABLE, DISABLE, REFRESH or PRIMARY
     */
    public static boolean handles(final FrostlakeParser.DatabaseActionContext action) {
        return action.replicationWord != null || action.REFRESH() != null || action.PRIMARY() != null;
    }

    /**
     * Whether an ALTER DATABASE's action is one a secondary database takes although it is read-only: a refresh and a
     * promotion, which are its own; a new name; its comment and its parameters, which are the secondary's own and
     * are not its primary's.
     *
     * @param action the action
     * @return whether a secondary database takes it
     */
    public static boolean secondaryTakes(final FrostlakeParser.DatabaseActionContext action) {
        if (action.REFRESH() != null || action.PRIMARY() != null || action.RENAME() != null) {
            return true;
        }
        if (action.tagSet() != null || action.tagUnset() != null || action.SWAP() != null
                || action.READ_ONLY() != null || action.replicationWord != null) {
            return false;
        }
        return action.SET() != null || action.UNSET() != null;
    }

    private DatabaseEngine engine() {
        return queryExecutor.getDatabaseEngine();
    }

    private AccountIdentity identity() {
        return AccountIdentity.of(queryExecutor.getEngineConfig());
    }

    /**
     * Runs one of replication's actions on a database.
     *
     * @param database the database the ALTER names
     * @param action   the action
     */
    public void alter(final Database database, final FrostlakeParser.DatabaseActionContext action) {
        if (action.REFRESH() != null) {
            refresh(database);
            return;
        }
        if (action.PRIMARY() != null) {
            AccountPrivileges.requireAdministrator(queryExecutor, catalog);
            if (database.getReplicaOf() == null) {
                throw ReplicationRefusals.notSecondary(database.getName());
            }
            throw new RuntimeException("Unsupported feature 'ALTER DATABASE PRIMARY'.");
        }
        final boolean failover = UnmodelledKindWords.is(action.replicationWord, "FAILOVER");
        final List<AccountName> named = new ArrayList<>();
        for (final FrostlakeParser.QualifiedNameContext written : action.qualifiedName()) {
            final String[] parts = ParseTreeText.qualifiedNameParts(written);
            if (parts.length > 2) {
                throw ReplicationRefusals.tooManyQualifiers(parts);
            }
            named.add(AccountName.of(parts));
        }
        AccountPrivileges.requireAdministrator(queryExecutor, catalog);
        if (database.getReplicaOf() != null) {
            throw ReplicationRefusals.secondary(database.getName());
        }
        final List<String> accounts = failover ? database.getFailoverAccounts() : database.getReplicationAccounts();
        if (action.DISABLE() != null) {
            if (named.isEmpty()) {
                accounts.clear();
            }
            for (final AccountName account : named) {
                remove(accounts, account);
            }
            return;
        }
        if (!StatementClock.isReplay() && queryExecutor.getEngineConfig().refusesUnknownReplicationAccounts()) {
            for (final AccountName account : named) {
                if (engine() == null || ReplicationPeers.find(account, engine()) == null) {
                    throw ReplicationRefusals.unknownAccount(account);
                }
            }
        }
        for (final AccountName account : named) {
            // The account itself always takes a replica of its own primary, and is never kept among the others.
            if (!account.names(identity()) && !holds(accounts, account)) {
                accounts.add(account.spelled());
            }
        }
        database.setReplicationPrimary(true);
    }

    private static boolean holds(final List<String> accounts, final AccountName account) {
        for (final String kept : accounts) {
            if (kept.equalsIgnoreCase(account.spelled())) {
                return true;
            }
        }
        return false;
    }

    private static void remove(final List<String> accounts, final AccountName account) {
        for (int i = accounts.size() - 1; i >= 0; i--) {
            if (accounts.get(i).equalsIgnoreCase(account.spelled())) {
                accounts.remove(i);
            }
        }
    }

    /**
     * Refreshes a secondary database from its primary: the primary's account is found, asked for a copy, and the
     * copy put in the secondary's place.
     */
    private void refresh(final Database database) {
        if (database.getReplicaOf() == null) {
            throw ReplicationRefusals.notSecondary(database.getName());
        }
        queryExecutor.requireOwnership("DATABASE", new String[] {database.getName()}, null);
        if (StatementClock.isReplay()) {
            // A log that replays asks no other account for anything: what a refresh brought is kept by the engine
            // that applied it, and the statement read again changes nothing.
            return;
        }
        // The secondary's name is all that is carried past the copy: while the primary's account is waited for,
        // other statements of this account may run, and the copy is applied to the database the name finds then.
        final String secondary = database.getName();
        final QualifiedName primary = QualifiedName.parse(database.getReplicaOf());
        final String[] account = Arrays.copyOf(primary.parts(), primary.size() - 1);
        final ReplicationPeer peer = engine() == null ? null : ReplicationPeers.find(AccountName.of(account), engine());
        if (peer == null) {
            throw ReplicationRefusals.primaryUnreachable(secondary, database.getReplicaOf());
        }
        final HeldReplica held = engine().heldReplica(secondary);
        final DatabaseCopy copy = peer.copyOf(primary.part(primary.size() - 1), identity(), held);
        if (copy == null) {
            engine().replicaUnchanged(secondary, database);
            return;
        }
        engine().applyReplica(secondary, copy);
    }

    /**
     * Judges the primary a CREATE DATABASE … AS REPLICA OF names, before anything is created: an identifier of an
     * account and a database, the account known - or taken at its word - and, where it is known, the database a
     * primary of it that allows this account.
     *
     * @param parts the primary's name as written, canonical: an organization, an account and a database, or an
     *              account's locator and a database
     */
    public void requirePrimary(final String[] parts) {
        if (parts.length > 3) {
            throw ReplicationRefusals.tooManyQualifiers(Arrays.copyOf(parts, parts.length - 1));
        }
        AccountPrivileges.requireAdministrator(queryExecutor, catalog);
        if (parts.length < 2 || StatementClock.isReplay()) {
            // A database's name alone names no account: nothing is known of it, and it is kept as written. And a
            // log that replays declares the secondary again without asking its primary's account.
            return;
        }
        final AccountName account = AccountName.of(Arrays.copyOf(parts, parts.length - 1));
        final ReplicationPeer peer = engine() == null ? null : ReplicationPeers.find(account, engine());
        if (peer == null) {
            if (queryExecutor.getEngineConfig().refusesUnknownReplicationAccounts()) {
                throw ReplicationRefusals.unknownAccount(account);
            }
            return;
        }
        peer.requirePrimary(parts[parts.length - 1], identity());
    }

    /**
     * Refuses to drop, or to replace, a primary that has secondary databases in this account or in another one of
     * this process: they are dropped first (documented). Replication disabled since takes no secondary database away.
     * One in an account this engine cannot ask is not known here and holds nothing back.
     *
     * @param database the database to be dropped
     */
    public void requireNoSecondaries(final Database database) {
        if (!database.isReplicationPrimary() || StatementClock.isReplay()) {
            // A log that replays drops what was dropped, whatever the other accounts hold by now.
            return;
        }
        final AccountIdentity own = identity();
        requireNoneOf(own, database, own, catalog.readAllDatabases());
        if (engine() != null) {
            for (final ReplicationPeer peer : ReplicationPeers.othersInProcess(engine())) {
                requireNoneOf(own, database, peer.identity(), peer.replicationDatabases());
            }
        }
    }

    private static void requireNoneOf(final AccountIdentity own, final Database primary,
                                      final AccountIdentity account, final List<Database> databases) {
        for (final Database database : databases) {
            if (database.getReplicaOf() != null && isPrimaryOf(own, primary.getName(), database)) {
                throw new DropDependencyRefusal(ReplicationRefusals.hasSecondaries(primary.getName(),
                    primaryName(account, database.getName())));
            }
        }
    }

    /** Whether the session sees a database of this account: a role with any privilege on it does (documented). */
    private boolean sees(final Database database) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        return security == null || security.sees("DATABASE", database.getName(), database.getOwner());
    }

    /**
     * The rows of SHOW REPLICATION DATABASES: this account's primaries and secondaries the session sees, and beside
     * them the databases of the accounts of this process they are linked with - a secondary's primary, and a primary's
     * secondaries in the accounts it is enabled for. A primary's row precedes its secondaries', and the databases of
     * an account stand by name.
     *
     * @param wanted the primary WITH PRIMARY narrows the listing to, as written and canonical, or null
     * @return the rows
     */
    public List<Row> rows(final String[] wanted) {
        final AccountIdentity own = identity();
        final List<Row> rows = new ArrayList<>();
        final List<String> listed = new ArrayList<>();
        final List<Database> databases = new ArrayList<>();
        for (final Database database : catalog.readAllDatabases()) {
            if (sees(database)) {
                databases.add(database);
            }
        }
        InProcessReplicationPeer.sortByName(databases);
        for (final Database database : databases) {
            if (!database.isReplicationPrimary() || SystemDatabase.is(database.getName())) {
                continue;
            }
            add(rows, listed, own, database, wanted);
            for (final Database secondary : databases) {
                if (secondary.getReplicaOf() != null && isPrimaryOf(own, database.getName(), secondary)) {
                    add(rows, listed, own, secondary, wanted);
                }
            }
            for (final String enabled : database.getReplicationAccounts()) {
                addSecondariesOf(rows, listed, AccountName.parse(enabled), database.getName(), wanted);
            }
        }
        for (final Database database : databases) {
            if (database.getReplicaOf() != null) {
                addPrimaryOf(rows, listed, database, wanted);
                add(rows, listed, own, database, wanted);
            }
        }
        return rows;
    }

    /** The row of a secondary's primary, where its account is an engine of this process that holds it. */
    private void addPrimaryOf(final List<Row> rows, final List<String> listed, final Database secondary,
                              final String[] wanted) {
        final QualifiedName primary = QualifiedName.parse(secondary.getReplicaOf());
        if (primary.size() < 2) {
            return;
        }
        final ReplicationPeer peer = peer(AccountName.of(Arrays.copyOf(primary.parts(), primary.size() - 1)));
        if (peer == null) {
            return;
        }
        for (final Database database : peer.replicationDatabases()) {
            if (database.isReplicationPrimary() && database.getName().equals(primary.part(primary.size() - 1))) {
                add(rows, listed, peer.identity(), database, wanted);
            }
        }
    }

    /** The rows of a primary's secondaries in an account it is enabled for, where that is an engine of this process. */
    private void addSecondariesOf(final List<Row> rows, final List<String> listed, final AccountName account,
                                  final String primary, final String[] wanted) {
        final ReplicationPeer peer = peer(account);
        if (peer == null) {
            return;
        }
        for (final Database database : peer.replicationDatabases()) {
            if (database.getReplicaOf() != null && isPrimaryOf(identity(), primary, database)) {
                add(rows, listed, peer.identity(), database, wanted);
            }
        }
    }

    /** Whether a database of an account is the primary a secondary was declared a replica of. */
    private static boolean isPrimaryOf(final AccountIdentity account, final String databaseName,
                                       final Database secondary) {
        final QualifiedName primary = QualifiedName.parse(secondary.getReplicaOf());
        return primary.size() >= 2 && primary.part(primary.size() - 1).equals(databaseName)
            && AccountName.of(Arrays.copyOf(primary.parts(), primary.size() - 1)).names(account);
    }

    /** Another account of this process, or null: this account's own databases are listed from its catalog. */
    private ReplicationPeer peer(final AccountName account) {
        if (engine() == null || account.names(identity())) {
            return null;
        }
        final ReplicationPeer peer = ReplicationPeers.find(account, engine());
        return peer instanceof InProcessReplicationPeer ? peer : null;
    }

    private static String primaryName(final AccountIdentity account, final String databaseName) {
        return QualifiedName.join(account.getOrganization(), account.getAccountName(), databaseName);
    }

    /** Adds a database's row once, unless WITH PRIMARY names another primary than its own. */
    private static void add(final List<Row> rows, final List<String> listed, final AccountIdentity account,
                            final Database database, final String[] wanted) {
        final boolean isPrimary = database.getReplicaOf() == null;
        final String primary = isPrimary ? primaryName(account, database.getName()) : database.getReplicaOf();
        if (wanted != null && !names(wanted, account, database, isPrimary)) {
            return;
        }
        final String key = primaryName(account, database.getName());
        if (listed.contains(key)) {
            return;
        }
        listed.add(key);
        final String own = QualifiedName.join(account.getOrganization(), account.getAccountName());
        rows.add(new Row(Arrays.asList((Object) account.getRegion(),
            ShowResultHelpers.createdOn(database.getCreatedTime()), account.getAccountName(), database.getName(),
            ShowResultHelpers.text(database.getComment()), isPrimary ? "true" : "false", primary,
            isPrimary ? allowed(database.getReplicationAccounts(), own) : "",
            isPrimary ? allowed(database.getFailoverAccounts(), own) : "",
            account.getOrganization(), account.getAccountLocator())));
    }

    /**
     * Whether WITH PRIMARY's name is a database's primary: an organization, an account and a database, or an
     * account's locator and a database.
     */
    private static boolean names(final String[] wanted, final AccountIdentity account, final Database database,
                                 final boolean isPrimary) {
        if (!isPrimary) {
            // A secondary is its primary's as it was declared: by the names WITH PRIMARY writes.
            return QualifiedName.join(wanted).equalsIgnoreCase(database.getReplicaOf());
        }
        if (wanted.length < 2 || !wanted[wanted.length - 1].equals(database.getName())) {
            return false;
        }
        return AccountName.of(Arrays.copyOf(wanted, wanted.length - 1)).names(account);
    }

    /** The accounts a primary is enabled for as a listing spells them: those named, then the primary's own. */
    private static String allowed(final List<String> accounts, final String own) {
        final StringBuilder spelled = new StringBuilder();
        for (final String account : accounts) {
            spelled.append(account).append(", ");
        }
        return spelled.append(own).toString();
    }
}
