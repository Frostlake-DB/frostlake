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
import dev.frostlake.config.EngineConfig;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * How one account finds another: the engines of this process, each under the organization and the account name of
 * its configuration, and the accounts an engine's configuration places at a URL.
 *
 * <p>An engine registers itself as it is made and leaves as it shuts down. The directory holds an engine weakly: one
 * that is dropped without a shutdown is forgotten with it. Where several engines carry one identity the one made
 * last answers for it, and an engine always answers for its own.
 */
public final class ReplicationPeers {

    /** The engines of this process, by {@code ORGANIZATION.ACCOUNT} in upper case, in the order they registered. */
    private static final Map<String, List<WeakReference<DatabaseEngine>>> ENGINES = new HashMap<>();

    private ReplicationPeers() {
    }

    /**
     * Makes an engine findable under the identity of its configuration.
     *
     * @param engine the engine
     */
    public static void register(final DatabaseEngine engine) {
        final String key = AccountName.of(AccountIdentity.of(engine.getConfig())).key();
        synchronized (ENGINES) {
            List<WeakReference<DatabaseEngine>> held = ENGINES.get(key);
            if (held == null) {
                held = new ArrayList<>();
                ENGINES.put(key, held);
            }
            forget(held, engine);
            held.add(new WeakReference<DatabaseEngine>(engine));
        }
    }

    /**
     * Takes an engine out of the directory.
     *
     * @param engine the engine
     */
    public static void unregister(final DatabaseEngine engine) {
        final String key = AccountName.of(AccountIdentity.of(engine.getConfig())).key();
        synchronized (ENGINES) {
            final List<WeakReference<DatabaseEngine>> held = ENGINES.get(key);
            if (held != null) {
                forget(held, engine);
                if (held.isEmpty()) {
                    ENGINES.remove(key);
                }
            }
        }
    }

    /** Drops an engine, and every engine that is gone, from the engines of one identity. */
    private static void forget(final List<WeakReference<DatabaseEngine>> held, final DatabaseEngine engine) {
        final Iterator<WeakReference<DatabaseEngine>> each = held.iterator();
        while (each.hasNext()) {
            final DatabaseEngine standing = each.next().get();
            if (standing == null || standing == engine) {
                each.remove();
            }
        }
    }

    /**
     * The account an organization and an account name stand for, as an engine reaches it.
     *
     * @param organization the organization's name
     * @param account      the account's name
     * @param asking       the engine that asks
     * @return the peer, or null when the account is not known to that engine
     */
    public static ReplicationPeer find(final String organization, final String account,
                                       final DatabaseEngine asking) {
        return find(AccountName.of(new String[] {organization, account}), asking);
    }

    /**
     * The account a name stands for, as an engine reaches it: the engine itself where the name is its own, an engine
     * of this process, or the server its configuration places the account at.
     *
     * @param account the account, by its organization and name or by its locator
     * @param asking  the engine that asks
     * @return the peer, or null when the account is not known to that engine
     */
    public static ReplicationPeer find(final AccountName account, final DatabaseEngine asking) {
        if (account.names(AccountIdentity.of(asking.getConfig()))) {
            return new InProcessReplicationPeer(asking);
        }
        final DatabaseEngine inProcess = registered(account);
        if (inProcess != null) {
            return new InProcessReplicationPeer(inProcess);
        }
        final EngineConfig config = asking.getConfig();
        final String property = EngineConfig.PROP_REPLICATION_PEER_PREFIX + account.key();
        final String url = config.getProperty(property, null);
        if (url == null || url.trim().isEmpty()) {
            return null;
        }
        return new ConfiguredReplicationPeer(account, url.trim(), config.getProperty(property + ".user", null),
            config.getProperty(property + ".password", null), config.getReplicationCopyWaitMillis());
    }

    /**
     * The other accounts of this process, each answered for by the engine registered last under its name.
     *
     * @param asking the engine that asks, whose own account is left out
     * @return the accounts
     */
    public static List<ReplicationPeer> othersInProcess(final DatabaseEngine asking) {
        final String own = AccountName.of(AccountIdentity.of(asking.getConfig())).key();
        final List<ReplicationPeer> peers = new ArrayList<>();
        synchronized (ENGINES) {
            for (final Map.Entry<String, List<WeakReference<DatabaseEngine>>> held : ENGINES.entrySet()) {
                final DatabaseEngine engine = held.getKey().equals(own) ? null : last(held.getValue());
                if (engine != null) {
                    peers.add(new InProcessReplicationPeer(engine));
                }
            }
        }
        return peers;
    }

    /** The engine registered last under an account's name, or the one whose locator the name is. */
    private static DatabaseEngine registered(final AccountName account) {
        synchronized (ENGINES) {
            if (account.organization() != null) {
                return last(ENGINES.get(account.key()));
            }
            DatabaseEngine found = null;
            for (final List<WeakReference<DatabaseEngine>> held : ENGINES.values()) {
                final DatabaseEngine engine = last(held);
                if (engine != null && account.names(AccountIdentity.of(engine.getConfig()))) {
                    found = engine;
                }
            }
            return found;
        }
    }

    private static DatabaseEngine last(final List<WeakReference<DatabaseEngine>> held) {
        if (held == null) {
            return null;
        }
        for (int i = held.size() - 1; i >= 0; i--) {
            final DatabaseEngine engine = held.get(i).get();
            if (engine != null) {
                return engine;
            }
        }
        return null;
    }
}
