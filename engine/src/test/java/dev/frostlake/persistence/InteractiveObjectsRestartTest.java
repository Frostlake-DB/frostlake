/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What a restart keeps of an interactive warehouse, an interactive table and an Iceberg table an external catalog
 * manages: the warehouse's type, its tables, its fallback warehouse and its five-second statement timeout; the
 * table's kind, with the statements it refuses; and the catalog's table the Iceberg table names, still refused when
 * read. Both ways an engine comes back are covered: from a snapshot, and from its write-ahead log.
 */
public class InteractiveObjectsRestartTest {

    @TempDir
    private Path dataDir;

    /** The engines a test leaves running as a process that ended would, shut down once the test is over. */
    private final List<DatabaseEngine> running = new ArrayList<DatabaseEngine>();

    @AfterEach
    public void shutDown() {
        for (final DatabaseEngine engine : running) {
            engine.shutdown();
        }
    }

    private EngineConfig snapshotConfig() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dataDir.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        return config;
    }

    private EngineConfig walConfig() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dataDir.resolve("wal.log").toString());
        return config;
    }

    private static void createObjects(final DatabaseEngine engine) {
        for (final String statement : new String[] {
            "USE ROLE ACCOUNTADMIN",
            "CREATE DATABASE io_db",
            "CREATE TABLE io_db.public.src (id INT, region VARCHAR)",
            "INSERT INTO io_db.public.src VALUES (1, 'eu'), (2, 'us')",
            "CREATE WAREHOUSE io_fallback",
            "CREATE INTERACTIVE TABLE io_db.public.served CLUSTER BY (id) AS SELECT id, region FROM io_db.public.src",
            "CREATE INTERACTIVE TABLE io_db.public.kept CLUSTER BY (id) TARGET_LAG = '1 day' WAREHOUSE = io_fallback"
                + " INITIALIZATION_WAREHOUSE = io_fallback COMMENT = 'refreshed' AS SELECT id, region FROM"
                + " io_db.public.src",
            "CREATE INTERACTIVE MATERIALIZED VIEW io_db.public.regions AS SELECT region, COUNT(*) AS n FROM"
                + " io_db.public.served GROUP BY region",
            "INSERT INTO io_db.public.src VALUES (3, 'ap')",
            "ALTER INTERACTIVE TABLE io_db.public.kept REFRESH",
            "ALTER INTERACTIVE TABLE io_db.public.kept SUSPEND",
            "CREATE INTERACTIVE WAREHOUSE io_wh TABLES (io_db.public.served) WAREHOUSE_SIZE = 'SMALL'"
                + " AUTO_SUSPEND = 86400 AUTO_RESUME = TRUE FALLBACK_WAREHOUSE = io_fallback",
            "ALTER WAREHOUSE io_wh ADD TABLES (io_db.public.src)",
            "USE WAREHOUSE io_fallback",
            "CREATE EXTERNAL VOLUME io_vol STORAGE_LOCATIONS = ((NAME = 'one' STORAGE_PROVIDER = 'S3'"
                + " STORAGE_BASE_URL = 's3://bucket/iceberg/'"
                + " STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::123456789012:role/r'))",
            "CREATE CATALOG INTEGRATION io_glue CATALOG_SOURCE = GLUE CATALOG_NAMESPACE = 'lake'"
                + " TABLE_FORMAT = ICEBERG GLUE_AWS_ROLE_ARN = 'arn:aws:iam::123456789012:role/r'"
                + " GLUE_CATALOG_ID = '123456789012' GLUE_REGION = 'us-east-1' ENABLED = TRUE",
            "CREATE ICEBERG TABLE io_db.public.lake_orders EXTERNAL_VOLUME = 'io_vol' CATALOG = 'io_glue'"
                + " CATALOG_TABLE_NAME = 'glue_orders'"}) {
            engine.execute(statement);
        }
    }

    /** Cells of the one row a listing answers, joined by a bar. */
    private static String cells(final DatabaseEngine engine, final String sql, final String... columns) {
        final ResultSet rs = engine.executeQuery(sql);
        assertEquals(1, rs.getRows().size(), sql);
        final Row row = rs.getRows().get(0);
        final StringBuilder out = new StringBuilder();
        for (final String column : columns) {
            out.append(out.length() == 0 ? "" : "|").append(row.getValue(rs.getColumnIndex(column)));
        }
        return out.toString();
    }

    private static String refusal(final DatabaseEngine engine, final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage();
    }

    private static void assertKept(final DatabaseEngine engine) {
        engine.execute("USE ROLE ACCOUNTADMIN");
        assertEquals("INTERACTIVE|Small|86400|true|IO_DB.PUBLIC.SERVED,IO_DB.PUBLIC.SRC",
            cells(engine, "SHOW WAREHOUSES LIKE 'IO_WH'", "type", "size", "auto_suspend", "auto_resume", "tables"));
        assertEquals("IO_FALLBACK|WAREHOUSE",
            cells(engine, "SHOW PARAMETERS LIKE 'FALLBACK_WAREHOUSE' FOR WAREHOUSE io_wh", "value", "level"));
        assertEquals("5", cells(engine, "SHOW PARAMETERS LIKE 'STATEMENT_TIMEOUT_IN_SECONDS' FOR WAREHOUSE io_wh",
            "value"));
        assertEquals("STANDARD|null", cells(engine, "SHOW WAREHOUSES LIKE 'IO_FALLBACK'", "type", "tables"));
        assertEquals("SERVED|(id)|2", cells(engine, "SHOW INTERACTIVE TABLES LIKE 'SERVED' IN ACCOUNT", "name", "cluster_by",
            "rows"));
        assertEquals("KEPT|(id)|3|1 day|IO_FALLBACK|refreshed|SUSPENDED|SUCCEEDED", cells(engine, "SHOW INTERACTIVE"
            + " TABLES LIKE 'KEPT' IN ACCOUNT", "name", "cluster_by", "rows", "target_lag", "refresh_warehouse",
            "comment", "scheduling_state", "last_completed_refresh_state"));
        assertEquals("create or replace INTERACTIVE TABLE IO_DB.PUBLIC.KEPT cluster by (id) target_lag = '1 day'"
            + " warehouse = IO_FALLBACK initialization_warehouse = IO_FALLBACK COMMENT='refreshed'\n as SELECT id,"
            + " region FROM io_db.public.src;", cells(engine, "SELECT GET_DDL('TABLE', 'io_db.public.kept', TRUE) AS d",
            "D"));
        assertEquals("create or replace interactive materialized view IO_DB.PUBLIC.REGIONS(\n\tREGION,\n\tN\n) as"
            + " SELECT region, COUNT(*) AS n FROM io_db.public.served GROUP BY region;",
            cells(engine, "SELECT GET_DDL('VIEW', 'io_db.public.regions', TRUE) AS d", "D"));
        assertEquals("SQL compilation error:\nInvalid operation DELETE on table 'SERVED': it is an interactive table.",
            refusal(engine, "DELETE FROM io_db.public.served"));
        assertEquals("2", cells(engine, "SELECT COUNT(*) AS n FROM io_db.public.served", "N"));
        assertEquals("IO_VOL|IO_GLUE|UNMANAGED|glue_orders|lake",
            cells(engine, "SHOW ICEBERG TABLES IN ACCOUNT", "external_volume_name", "catalog_name",
                "iceberg_table_type", "catalog_table_name", "catalog_namespace"));
        assertEquals("Unsupported feature 'reading Iceberg table LAKE_ORDERS': the catalog integration IO_GLUE manages its"
            + " data and metadata outside, which Frostlake does not read.",
            refusal(engine, "SELECT COUNT(*) FROM io_db.public.lake_orders"));
    }

    @Test
    public void theyComeBackFromASnapshot() {
        final DatabaseEngine first = new DatabaseEngine(snapshotConfig());
        createObjects(first);
        assertKept(first);
        first.shutdown();
        final DatabaseEngine second = new DatabaseEngine(snapshotConfig());
        running.add(second);
        assertKept(second);
    }

    @Test
    public void theyComeBackFromTheWriteAheadLog() {
        final DatabaseEngine first = new DatabaseEngine(walConfig());
        running.add(first);
        createObjects(first);
        assertKept(first);
        // The first engine is left as a process that ended would leave it: the second reads its log.
        final DatabaseEngine second = new DatabaseEngine(walConfig());
        running.add(second);
        assertKept(second);
    }
}
