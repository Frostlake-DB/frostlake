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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.FailoverGroup;
import dev.frostlake.metastore.model.ResourceMonitor;
import dev.frostlake.metastore.model.Share;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A resource monitor, a share, a failover group and a secondary database come back from a snapshot as they were
 * declared: an engine restored from one - with no write-ahead log to replay their statements - lost them all.
 */
public class AccountObjectPersistenceTest {

    @TempDir
    private Path dataDir;

    private EngineConfig config() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dataDir.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        return config;
    }

    @Test
    public void theyComeBackFromASnapshot() {
        final DatabaseEngine first = new DatabaseEngine(config());
        first.execute("CREATE DATABASE AO_DB");
        first.execute("CREATE RESOURCE MONITOR ao_rm WITH CREDIT_QUOTA = 100 TRIGGERS ON 40 PERCENT DO NOTIFY"
            + " ON 90 PERCENT DO SUSPEND ON 100 PERCENT DO SUSPEND_IMMEDIATE");
        first.execute("CREATE SHARE ao_sh COMMENT = 'one'");
        first.execute("CREATE FAILOVER GROUP ao_fg OBJECT_TYPES = DATABASES ALLOWED_DATABASES = AO_DB"
            + " ALLOWED_ACCOUNTS = org1.acc1 REPLICATION_SCHEDULE = '10 MINUTE'");
        first.execute("CREATE DATABASE AO_SD AS REPLICA OF org1.acc1.AO_DB");
        final String replicaOf = first.getCatalog().getDatabase("AO_SD").getReplicaOf();
        assertNotNull(replicaOf);
        first.shutdown();

        final DatabaseEngine second = new DatabaseEngine(config());
        try {
            final Catalog catalog = second.getCatalog();
            final ResourceMonitor monitor = catalog.getResourceMonitors().find("AO_RM");
            assertNotNull(monitor, "the resource monitor");
            assertEquals(0, new BigDecimal("100").compareTo(monitor.getCreditQuota()));
            assertEquals(Arrays.asList(Integer.valueOf(40)), monitor.getNotifyAt());
            assertEquals(Integer.valueOf(90), monitor.getSuspendAt());
            assertEquals(Integer.valueOf(100), monitor.getSuspendImmediatelyAt());
            final Share share = catalog.getShares().find("AO_SH");
            assertNotNull(share, "the share");
            assertEquals("one", share.getComment());
            final FailoverGroup group = catalog.getFailoverGroups().find("AO_FG");
            assertNotNull(group, "the failover group");
            assertTrue(group.isFailover());
            assertEquals(Arrays.asList("DATABASES"), group.getObjectTypes());
            assertEquals(Arrays.asList("AO_DB"), group.getAllowedDatabases());
            assertEquals(Arrays.asList("ORG1.ACC1"), group.getAllowedAccounts());
            assertEquals("10 MINUTE", group.getReplicationSchedule());
            assertEquals(replicaOf, catalog.getDatabase("AO_SD").getReplicaOf());
            assertEquals(1, second.execute("SHOW SHARES LIKE 'AO_SH'").getResultSets().get(0).getRows().size());
            assertEquals(1, second.execute("SHOW RESOURCE MONITORS LIKE 'AO_RM'").getResultSets().get(0).getRows()
                .size());
        } finally {
            second.shutdown();
        }
    }
}
