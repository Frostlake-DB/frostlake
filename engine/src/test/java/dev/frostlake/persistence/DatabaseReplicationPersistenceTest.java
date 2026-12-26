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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.storage.ResultSet;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What replication declares survives a restart: the accounts a primary is enabled for, for replication and for
 * failover, a secondary database with its primary, and what a secondary database holds, which is saved as an
 * ordinary database's content is. A snapshot keeps them, and so does the write-ahead log, whose replay reads the
 * statements again without asking the primary's account for anything.
 */
public class DatabaseReplicationPersistenceTest {

    @TempDir
    private Path dataDir;

    private EngineConfig identity(final String account) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_ORGANIZATION_NAME, "KEPT");
        config.setProperty(EngineConfig.PROP_ACCOUNT_NAME, account);
        config.setProperty(EngineConfig.PROP_ACCOUNT_ID, "L" + account);
        return config;
    }

    private EngineConfig snapshotConfig(final String account) throws IOException {
        final Path dir = dataDir.resolve("snap_" + account);
        Files.createDirectories(dir.resolve("stages"));
        final EngineConfig config = identity(account);
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dir.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, dir.resolve("stages").toString());
        return config;
    }

    private EngineConfig walConfig(final String account) throws IOException {
        final Path dir = dataDir.resolve("wal_" + account);
        Files.createDirectories(dir.resolve("stages"));
        final EngineConfig config = identity(account);
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, dir.resolve("stages").toString());
        return config;
    }

    /** A statement's rows, each cell after a bar and the rows apart by {@code ;;}, every moment masked. */
    private static String rows(final DatabaseEngine engine, final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final StringBuilder out = new StringBuilder();
        while (rs.next()) {
            out.append(out.length() == 0 ? "" : " ;; ");
            for (int c = 0; c < rs.getColumnCount(); c++) {
                out.append(c == 0 ? "" : "|").append(rs.getValue(c));
            }
        }
        return out.toString().replaceAll("\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z", "<TS>");
    }

    private static String refusal(final DatabaseEngine engine, final String sql) {
        try {
            engine.execute(sql);
            return "ran";
        } catch (final RuntimeException refused) {
            return refused.getMessage();
        }
    }

    private static void declare(final DatabaseEngine primary, final DatabaseEngine secondary) {
        primary.execute("CREATE DATABASE sales COMMENT = 'the primary'");
        primary.execute("CREATE DATABASE once");
        primary.execute("ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS kept.b, kept.c IGNORE EDITION CHECK");
        primary.execute("ALTER DATABASE sales ENABLE FAILOVER TO ACCOUNTS kept.c");
        primary.execute("ALTER DATABASE sales DISABLE REPLICATION TO ACCOUNTS kept.c");
        primary.execute("ALTER DATABASE once ENABLE REPLICATION TO ACCOUNTS kept.b");
        primary.execute("ALTER DATABASE once DISABLE REPLICATION");
        secondary.execute("CREATE DATABASE sales_r AS REPLICA OF kept.a.sales COMMENT = 'the secondary'");
        secondary.execute("CREATE DATABASE far_r AS REPLICA OF other.acct.far");
        secondary.execute("ALTER DATABASE sales_r SET DATA_RETENTION_TIME_IN_DAYS = 4");
    }

    private static final String SALES =
        "AWS_US_EAST_1|<TS>|A|SALES|the primary|true|KEPT.A.SALES|KEPT.B, KEPT.A|KEPT.C, KEPT.A|KEPT|LA";

    private static final String SALES_R =
        "AWS_US_EAST_1|<TS>|B|SALES_R|the secondary|false|KEPT.A.SALES|||KEPT|LB";

    private static final String FAR_R = "AWS_US_EAST_1|<TS>|B|FAR_R||false|OTHER.ACCT.FAR|||KEPT|LB";

    /** What the primary's account lists while the secondary's is in the process too. */
    private static final String PRIMARY_ROWS =
        "AWS_US_EAST_1|<TS>|A|ONCE||true|KEPT.A.ONCE|KEPT.A|KEPT.A|KEPT|LA ;; " + SALES + " ;; " + SALES_R;

    /** What the secondary's account lists alone, and with the primary's in the process. */
    private static final String SECONDARY_ROWS = FAR_R + " ;; " + SALES_R;

    private static final String SECONDARY_ROWS_LINKED = FAR_R + " ;; " + SALES + " ;; " + SALES_R;

    private static void assertDeclared(final DatabaseEngine primary, final DatabaseEngine secondary) {
        final Database sales = primary.getCatalog().getDatabase("SALES");
        assertTrue(sales.isReplicationPrimary());
        assertEquals(Arrays.asList("KEPT.B"), sales.getReplicationAccounts());
        assertEquals(Arrays.asList("KEPT.C"), sales.getFailoverAccounts());
        assertTrue(primary.getCatalog().getDatabase("ONCE").isReplicationPrimary());
        assertEquals(PRIMARY_ROWS, rows(primary, "SHOW REPLICATION DATABASES"));
        assertEquals("KEPT.A.SALES", secondary.getCatalog().getDatabase("SALES_R").getReplicaOf());
        assertEquals(SECONDARY_ROWS_LINKED, rows(secondary, "SHOW REPLICATION DATABASES"));
        assertEquals("<TS>|SALES_R|N|N|KEPT.A.SALES|SYSADMIN|the secondary||4|STANDARD|ROLE|null|null|null",
            rows(secondary, "SHOW DATABASES LIKE 'SALES_R'"));
        // Restored, a secondary database is read-only as before.
        assertEquals("Database 'SALES_R' is read-only", refusal(secondary, "CREATE SCHEMA sales_r.s"));
        assertEquals("Database 'FAR_R' is read-only", refusal(secondary, "CREATE TABLE far_r.public.t (a INT)"));
    }

    @Test
    public void aSnapshotKeepsThePrimarysAccountsAndTheSecondaryDatabases() throws IOException {
        DatabaseEngine primary = new DatabaseEngine(snapshotConfig("A"));
        DatabaseEngine secondary = new DatabaseEngine(snapshotConfig("B"));
        declare(primary, secondary);
        primary.shutdown();
        secondary.shutdown();

        // The secondary's account starts alone: its primary's account is asked for nothing.
        secondary = new DatabaseEngine(snapshotConfig("B"));
        try {
            assertEquals(SECONDARY_ROWS, rows(secondary, "SHOW REPLICATION DATABASES"));
            primary = new DatabaseEngine(snapshotConfig("A"));
            try {
                assertDeclared(primary, secondary);
            } finally {
                primary.shutdown();
            }
        } finally {
            secondary.shutdown();
        }
    }

    @Test
    public void theWriteAheadLogReplaysTheStatementsWithoutThePrimarysAccount() throws IOException {
        DatabaseEngine primary = new DatabaseEngine(walConfig("A"));
        DatabaseEngine secondary = new DatabaseEngine(walConfig("B"));
        declare(primary, secondary);
        // A refresh leaves no statement in the log to replay: what it applied lies in a file beside the log.
        secondary.execute("ALTER DATABASE sales_r REFRESH");
        primary.shutdown();
        secondary.shutdown();

        // Replayed with no primary's account in the process, and by an engine that refuses unknown accounts: the
        // secondary databases are declared again as the log has them.
        final EngineConfig strict = walConfig("B");
        strict.setProperty(EngineConfig.PROP_REPLICATION_UNKNOWN_ACCOUNTS, "refuse");
        secondary = new DatabaseEngine(strict);
        try {
            assertTrue(secondary.getWalReplayFailures().isEmpty(), String.valueOf(secondary.getWalReplayFailures()));
            assertEquals(SECONDARY_ROWS, rows(secondary, "SHOW REPLICATION DATABASES"));
            primary = new DatabaseEngine(walConfig("A"));
            try {
                assertTrue(primary.getWalReplayFailures().isEmpty(), String.valueOf(primary.getWalReplayFailures()));
                assertDeclared(primary, secondary);
            } finally {
                primary.shutdown();
            }
        } finally {
            secondary.shutdown();
        }
    }

    @Test
    public void whatASecondaryDatabaseHoldsIsSavedAsAnOrdinaryDatabasesContentIs() throws IOException {
        final DatabaseEngine first = new DatabaseEngine(snapshotConfig("C"));
        first.execute("CREATE DATABASE filled");
        first.execute("CREATE TABLE filled.public.t (a INT, b VARCHAR)");
        first.execute("INSERT INTO filled.public.t VALUES (1, 'one'), (2, 'two')");
        first.execute("CREATE VIEW filled.public.v AS SELECT a FROM filled.public.t WHERE a > 1");
        first.execute("CREATE SEQUENCE filled.public.sq START = 5");
        // As a refresh leaves it: an ordinary database's content in a database that is a secondary.
        first.getCatalog().getDatabase("FILLED").setReplicaOf("KEPT.A.FILLED");
        first.shutdown();

        final DatabaseEngine second = new DatabaseEngine(snapshotConfig("C"));
        try {
            assertEquals("KEPT.A.FILLED", second.getCatalog().getDatabase("FILLED").getReplicaOf());
            assertEquals("1|one ;; 2|two", rows(second, "SELECT a, b FROM filled.public.t ORDER BY a"));
            assertEquals("2", rows(second, "SELECT a FROM filled.public.v"));
            assertEquals("Database 'FILLED' is read-only",
                refusal(second, "INSERT INTO filled.public.t VALUES (3, 'x')"));
            assertEquals("Database 'FILLED' is read-only", refusal(second, "SELECT filled.public.sq.NEXTVAL"));
            assertEquals("AWS_US_EAST_1|<TS>|C|FILLED||false|KEPT.A.FILLED|||KEPT|LC",
                rows(second, "SHOW REPLICATION DATABASES"));
        } finally {
            second.shutdown();
        }
    }
}
