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

import java.util.ArrayList;
import java.util.List;

/**
 * An account configured as a server at a URL ({@code replication.peer.<ORG>.<ACCOUNT>}), with the user and the
 * password a server that asks for them takes. The account is known, so a statement that names it is read; nothing
 * is fetched from it, so what needs its answer is refused.
 */
public final class ConfiguredReplicationPeer implements ReplicationPeer {

    private final AccountName account;
    private final String url;
    private final String user;
    private final String password;

    /**
     * @param account  the account the configuration names
     * @param url      the server's URL
     * @param user     the user to log in as, or null
     * @param password the user's password, or null
     */
    public ConfiguredReplicationPeer(final AccountName account, final String url, final String user,
                                     final String password) {
        this.account = account;
        this.url = url;
        this.user = user;
        this.password = password;
    }

    /** @return the server's URL */
    public String url() {
        return url;
    }

    /** @return the user to log in as, or null where none is configured */
    public String user() {
        return user;
    }

    /** @return the user's password, or null where none is configured */
    public String password() {
        return password;
    }

    @Override
    public AccountIdentity identity() {
        return new AccountIdentity(account.organization(), account.account(), null, null);
    }

    @Override
    public void requirePrimary(final String databaseName, final AccountIdentity asking) {
        throw ReplicationRefusals.urlNotAvailable(account, url);
    }

    @Override
    public DatabaseCopy copyOf(final String databaseName, final AccountIdentity asking) {
        throw ReplicationRefusals.urlNotAvailable(account, url);
    }

    @Override
    public List<Database> replicationDatabases() {
        return new ArrayList<>();
    }
}
