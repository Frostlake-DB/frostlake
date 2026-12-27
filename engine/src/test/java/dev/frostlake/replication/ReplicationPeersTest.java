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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.AccountIdentity;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.persistence.DatabaseCopy;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * How one account finds another: an engine is findable by the organization and the account name of its
 * configuration from the moment it is made until it shuts down, by its locator too, and an account its
 * configuration places at a URL is known without being reached.
 */
public class ReplicationPeersTest {

    private static DatabaseEngine engineOf(final ReplicationPeer peer) {
        return ((InProcessReplicationPeer) peer).engine();
    }

    @Test
    public void anEngineIsFoundByItsIdentityUntilItShutsDown() {
        final DatabaseEngine one = ReplicationAccounts.account("PEERS", "ONE", "PL1");
        final DatabaseEngine two = ReplicationAccounts.account("PEERS", "TWO", "PL2");
        try {
            assertSame(two, engineOf(ReplicationPeers.find("PEERS", "TWO", one)));
            assertSame(two, engineOf(ReplicationPeers.find("peers", "two", one)));
            assertSame(one, engineOf(ReplicationPeers.find("PEERS", "ONE", two)));
            // By its locator alone.
            assertSame(two, engineOf(ReplicationPeers.find(AccountName.of(new String[] {"PL2"}), one)));
            // An engine is its own account's peer.
            assertSame(one, engineOf(ReplicationPeers.find("PEERS", "ONE", one)));
            final AccountIdentity identity = ReplicationPeers.find("PEERS", "TWO", one).identity();
            assertEquals("PEERS|TWO|PL2", identity.getOrganization() + "|" + identity.getAccountName() + "|"
                + identity.getAccountLocator());
            assertNull(ReplicationPeers.find("PEERS", "NOSUCH", one));
            assertNull(ReplicationPeers.find("OTHER", "TWO", one));
            assertNull(ReplicationPeers.find(AccountName.of(new String[] {"TWO"}), one));
        } finally {
            two.shutdown();
            try {
                assertNull(ReplicationPeers.find("PEERS", "TWO", one));
            } finally {
                one.shutdown();
            }
        }
    }

    @Test
    public void ofTwoEnginesOfOneIdentityTheOneMadeLastAnswers() {
        final DatabaseEngine asking = ReplicationAccounts.account("PEERS", "ASK", "PL0");
        final DatabaseEngine first = ReplicationAccounts.account("PEERS", "DUP", "PL3");
        final DatabaseEngine second = ReplicationAccounts.account("PEERS", "DUP", "PL3");
        try {
            assertSame(second, engineOf(ReplicationPeers.find("PEERS", "DUP", asking)));
            // Each is its own account's peer all the same.
            assertSame(first, engineOf(ReplicationPeers.find("PEERS", "DUP", first)));
            second.shutdown();
            assertSame(first, engineOf(ReplicationPeers.find("PEERS", "DUP", asking)));
        } finally {
            second.shutdown();
            first.shutdown();
            asking.shutdown();
        }
    }

    @Test
    public void aCloneAndAnEngineConfiguredNotToRegisterAnswerForNoAccount() throws IOException, ClassNotFoundException {
        final DatabaseEngine asking = ReplicationAccounts.account("PEERS", "ASK2", "PL4");
        final DatabaseEngine original = ReplicationAccounts.account("PEERS", "ORIG", "PL5");
        final DatabaseEngine clone = original.cloneInstance();
        final EngineConfig hidden = ReplicationAccounts.config("PEERS", "HIDDEN", "PL6");
        hidden.setProperty(EngineConfig.PROP_REPLICATION_REGISTER, "false");
        final DatabaseEngine unregistered = new DatabaseEngine(hidden);
        try {
            assertSame(original, engineOf(ReplicationPeers.find("PEERS", "ORIG", asking)));
            assertNull(ReplicationPeers.find("PEERS", "HIDDEN", asking));
        } finally {
            unregistered.shutdown();
            clone.shutdown();
            original.shutdown();
            asking.shutdown();
        }
    }

    @Test
    public void anAccountAtAConfiguredUrlIsKnownAfterTheEnginesOfTheProcess() {
        final EngineConfig config = ReplicationAccounts.config("PEERS", "ASK3", "PL7");
        config.setProperty(EngineConfig.PROP_REPLICATION_PEER_PREFIX + "PEERS.FAR", " http://localhost:1 ");
        config.setProperty(EngineConfig.PROP_REPLICATION_PEER_PREFIX + "PEERS.NEAR", "http://near.example:18082");
        final DatabaseEngine asking = new DatabaseEngine(config);
        final DatabaseEngine near = ReplicationAccounts.account("PEERS", "NEAR", "PL8");
        try {
            final ReplicationPeer far = ReplicationPeers.find("PEERS", "FAR", asking);
            assertEquals(ConfiguredReplicationPeer.class, far.getClass());
            assertEquals("http://localhost:1", ((ConfiguredReplicationPeer) far).url());
            assertNull(((ConfiguredReplicationPeer) far).user());
            assertEquals("PEERS|FAR", far.identity().getOrganization() + "|" + far.identity().getAccountName());
            assertEquals(0, far.replicationDatabases().size());
            final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    far.copyOf("DB", AccountIdentity.of(asking.getConfig()), null);
                }
            });
            assertTrue(refused.getMessage().startsWith(
                "Account 'PEERS.FAR' could not be asked at http://localhost:1: "), refused.getMessage());
            // An engine of the process answers before a URL configured for the same account.
            assertSame(near, engineOf(ReplicationPeers.find("PEERS", "NEAR", asking)));
        } finally {
            near.shutdown();
            asking.shutdown();
        }
    }

    @Test
    public void aCopyOfADatabaseIsTakenThroughItsPeerAndAppliedToASecondaryDatabaseAlone() {
        final DatabaseEngine primary = ReplicationAccounts.account("PEERS", "P1", "PL9");
        final DatabaseEngine secondary = ReplicationAccounts.account("PEERS", "S1", "PL10");
        try {
            primary.execute("CREATE DATABASE d");
            primary.execute("ALTER DATABASE d ENABLE REPLICATION TO ACCOUNTS peers.s1");
            final ReplicationPeer peer = ReplicationPeers.find("PEERS", "P1", secondary);
            peer.requirePrimary("D", AccountIdentity.of(secondary.getConfig()));
            final DatabaseCopy copy = peer.copyOf("D", AccountIdentity.of(secondary.getConfig()), null);
            assertEquals("PEERS|P1|D", copy.sourceOrganization() + "|" + copy.sourceAccount() + "|"
                + copy.sourceDatabase());
            final RuntimeException apply = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    secondary.applyReplica("D", copy);
                }
            });
            assertEquals("SQL compilation error:\nDatabase 'D' does not exist or not authorized.",
                apply.getMessage());
            secondary.execute("CREATE DATABASE d");
            final RuntimeException local = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    secondary.applyReplica("D", copy);
                }
            });
            assertEquals("SQL compilation error:\nDatabase 'D' is not a secondary database.", local.getMessage());
        } finally {
            secondary.shutdown();
            primary.shutdown();
        }
    }
}
