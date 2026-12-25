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

import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Database replication between two accounts by its statements alone: a primary enabled for an account, a secondary
 * made of it there, refreshed, read, refreshed again after the primary changed and dropped objects, refused every
 * write, listed on both sides, and there again after both accounts' engines start again - from saved snapshots and
 * from write-ahead logs - in both lock modes.
 */
public class ReplicationEndToEndTest {

    private Path primaryDir;
    private Path secondaryDir;
    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;

    @BeforeEach
    public void setUp() throws IOException {
        primaryDir = Files.createTempDirectory("replication_e2e_primary_");
        secondaryDir = Files.createTempDirectory("replication_e2e_secondary_");
        // Made first: a data directory that holds anything else before its engine starts reads as a former version's.
        Files.createDirectories(primaryDir.resolve("stages"));
        Files.createDirectories(secondaryDir.resolve("stages"));
    }

    @AfterEach
    public void tearDown() {
        if (primary != null) {
            primary.close();
        }
        if (secondary != null) {
            secondary.close();
        }
        deleteRecursively(primaryDir.toFile());
        deleteRecursively(secondaryDir.toFile());
    }

    private static void deleteRecursively(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    private static Properties logged(final Path dir) {
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return settings;
    }

    private static Properties saved(final Path dir) {
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dir.toString());
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        return settings;
    }

    private void open(final boolean parallelWrites, final Properties ofPrimary, final Properties ofSecondary) {
        primary = ReplicaTestAccount.open("PRIM", parallelWrites, ofPrimary);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, ofSecondary);
    }

    private void fillPrimary() {
        primary.run("CREATE WAREHOUSE wh", "CREATE DATABASE sales", "USE SCHEMA sales.public",
            "CREATE TABLE orders (id INT, amount INT)", "INSERT INTO orders VALUES (1, 10), (2, 20)",
            "CREATE TABLE gone (x INT)", "CREATE VIEW big_orders AS SELECT id FROM orders WHERE amount > 15",
            "CREATE SEQUENCE order_ids START = 3", "SELECT order_ids.NEXTVAL",
            "CREATE TASK nightly WAREHOUSE = wh SCHEDULE = '60 MINUTE' AS SELECT 1", "ALTER TASK nightly RESUME");
    }

    private void changePrimary() {
        primary.run("USE SCHEMA sales.public", "INSERT INTO orders VALUES (3, 30)", "DELETE FROM orders WHERE id = 1",
            "DROP TABLE gone", "CREATE TABLE added (y VARCHAR)", "INSERT INTO added VALUES ('new')",
            "SELECT order_ids.NEXTVAL");
    }

    private void assertFirstRefresh() {
        assertEquals("1|10 ;; 2|20", secondary.say("SELECT id, amount FROM sales_r.public.orders ORDER BY 1"));
        assertEquals("2", secondary.say("SELECT id FROM sales_r.public.big_orders"));
        assertEquals("GONE ;; ORDERS", secondary.say("SELECT table_name FROM sales_r.information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' AND table_type = 'BASE TABLE' ORDER BY 1"));
    }

    private void assertSecondRefresh() {
        assertEquals("2|20 ;; 3|30", secondary.say("SELECT id, amount FROM sales_r.public.orders ORDER BY 1"));
        assertEquals("2 ;; 3", secondary.say("SELECT id FROM sales_r.public.big_orders ORDER BY 1"));
        assertEquals("ADDED ;; ORDERS", secondary.say("SELECT table_name FROM sales_r.information_schema.tables"
            + " WHERE table_schema = 'PUBLIC' AND table_type = 'BASE TABLE' ORDER BY 1"));
        assertEquals("new", secondary.say("SELECT y FROM sales_r.public.added"));
        assertEquals("ORDER_IDS|SALES_R|PUBLIC|5|1",
            secondary.say("SHOW SEQUENCES IN SCHEMA sales_r.public").substring(0, 28));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSecondaryDatabaseIsMadeRefreshedReadAndRefusedEveryWrite(final boolean parallelWrites) {
        open(parallelWrites, new Properties(), new Properties());
        fillPrimary();
        secondary.replicate("sales_r", primary, "sales");
        // Declared and not refreshed yet, it holds nothing of its primary.
        assertEquals("", secondary.say("SELECT table_name FROM sales_r.information_schema.tables"
            + " WHERE table_schema = 'PUBLIC'"));
        assertEquals("Statement executed successfully.", secondary.say("ALTER DATABASE sales_r REFRESH"));
        assertFirstRefresh();
        changePrimary();
        assertFirstRefresh();
        assertEquals("Statement executed successfully.", secondary.say("ALTER DATABASE sales_r REFRESH"));
        assertSecondRefresh();
        // What a refresh brought is read-only, as the database was before it.
        final String readOnly = "REFUSED Database 'SALES_R' is read-only";
        secondary.assertEngineAnswer(readOnly, "CREATE TABLE sales_r.public.mine (a INT)");
        secondary.assertEngineAnswer(readOnly, "INSERT INTO sales_r.public.orders VALUES (9, 90)");
        secondary.assertEngineAnswer(readOnly, "DROP TABLE sales_r.public.added");
        secondary.assertEngineAnswer(readOnly, "ALTER TASK sales_r.public.nightly RESUME");
        secondary.assertEngineAnswer(readOnly, "SELECT sales_r.public.order_ids.NEXTVAL");
        assertSecondRefresh();
        // Each side lists the primary and the secondary, and the secondary names its primary.
        final String listed = "AWS_US_EAST_1|<TIME>|PRIM|SALES||true|REPORG.PRIM.SALES|REPORG.SEC, REPORG.PRIM|REPORG.PRIM"
            + "|REPORG|LOCPRIM ;; AWS_US_EAST_1|<TIME>|SEC|SALES_R||false|REPORG.PRIM.SALES|||REPORG|LOCSEC";
        secondary.assertEngineListing(listed, "SHOW REPLICATION DATABASES");
        primary.assertEngineListing(listed, "SHOW REPLICATION DATABASES");
        // The primary is written as before.
        primary.run("INSERT INTO sales.public.orders VALUES (4, 40)");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void bothAccountsStartAgainFromSavedSnapshots(final boolean parallelWrites) {
        restartsOver(parallelWrites, true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void bothAccountsStartAgainFromTheirWriteAheadLogs(final boolean parallelWrites) {
        restartsOver(parallelWrites, false);
    }

    private void restartsOver(final boolean parallelWrites, final boolean snapshots) {
        open(parallelWrites, snapshots ? saved(primaryDir) : logged(primaryDir),
            snapshots ? saved(secondaryDir) : logged(secondaryDir));
        fillPrimary();
        secondary.replicate("sales_r", primary, "sales");
        assertEquals("Statement executed successfully.", secondary.say("ALTER DATABASE sales_r REFRESH"));
        primary.close();
        secondary.close();
        // The secondary's account starts first and alone: it holds what its refresh brought.
        secondary = ReplicaTestAccount.open("SEC", parallelWrites,
            snapshots ? saved(secondaryDir) : logged(secondaryDir));
        assertEquals("[]", String.valueOf(secondary.engine().getWalReplayFailures()));
        assertFirstRefresh();
        primary = ReplicaTestAccount.open("PRIM", parallelWrites,
            snapshots ? saved(primaryDir) : logged(primaryDir));
        assertEquals("[]", String.valueOf(primary.engine().getWalReplayFailures()));
        changePrimary();
        assertFirstRefresh();
        assertEquals("Statement executed successfully.", secondary.say("ALTER DATABASE sales_r REFRESH"));
        assertSecondRefresh();
        secondary.assertEngineAnswer("REFUSED Database 'SALES_R' is read-only",
            "INSERT INTO sales_r.public.orders VALUES (9, 90)");
        secondary.close();
        secondary = ReplicaTestAccount.open("SEC", parallelWrites,
            snapshots ? saved(secondaryDir) : logged(secondaryDir));
        assertEquals("[]", String.valueOf(secondary.engine().getWalReplayFailures()));
        assertSecondRefresh();
    }
}
