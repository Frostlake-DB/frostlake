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
package dev.frostlake.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.query.MeasuredCellsTestSupport;
import dev.frostlake.storage.Row;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The parameters an Iceberg table keeps of its own, as SHOW PARAMETERS … IN TABLE lists them: the volume, the
 * catalog and the storage serialization policy its CREATE gave it, and what ALTER ICEBERG TABLE sets and unsets.
 */
public class IcebergTableParametersTest extends MeasuredCellsTestSupport {

    private static final String SHOWN = "SHOW PARAMETERS LIKE '%s' IN TABLE %s ->> SELECT \"key\", \"value\","
        + " \"level\" FROM $1";
    private static final String VOLUME = "CREATE EXTERNAL VOLUME \"ip_vol\" STORAGE_LOCATIONS = ((NAME = 'one'"
        + " STORAGE_PROVIDER = 'S3' STORAGE_BASE_URL = 's3://bucket/iceberg/'"
        + " STORAGE_AWS_ROLE_ARN = 'arn:aws:iam::123456789012:role/r'))";

    @TempDir
    private Path directory;

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the volume is invented here");
    }

    private static String shown(final String parameter, final String table) {
        return String.format(SHOWN, parameter, table);
    }

    @Test
    public void aManagedTableKeepsItsVolumeAndItsPolicy() {
        engine.execute("CREATE ICEBERG TABLE ip_plain (a INT)");
        assertEngineAnswer("EXTERNAL_VOLUME|SNOWFLAKE_MANAGED|TABLE", shown("EXTERNAL_VOLUME", "ip_plain"));
        assertEngineAnswer("STORAGE_SERIALIZATION_POLICY|OPTIMIZED|TABLE",
            shown("STORAGE_SERIALIZATION_POLICY", "ip_plain"));
        engine.execute("CREATE ICEBERG TABLE ip_named (a INT) CATALOG = 'SNOWFLAKE'"
            + " STORAGE_SERIALIZATION_POLICY = COMPATIBLE");
        assertEngineAnswer("CATALOG|SNOWFLAKE|TABLE", shown("CATALOG", "ip_named"));
        assertEngineAnswer("STORAGE_SERIALIZATION_POLICY|COMPATIBLE|TABLE",
            shown("STORAGE_SERIALIZATION_POLICY", "ip_named"));
    }

    @Test
    public void aVolumeIsShownAsItWasWritten() {
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute(VOLUME);
        try {
            engine.execute("CREATE ICEBERG TABLE ip_vol_t (a INT) EXTERNAL_VOLUME = '\"ip_vol\"' CATALOG = 'SNOWFLAKE'");
            assertEngineAnswer("EXTERNAL_VOLUME|\"ip_vol\"|TABLE", shown("EXTERNAL_VOLUME", "ip_vol_t"));
        } finally {
            engine.execute("DROP TABLE IF EXISTS ip_vol_t");
            engine.execute("DROP EXTERNAL VOLUME IF EXISTS \"ip_vol\"");
        }
    }

    @Test
    public void alterSetsAndUnsetsWhatTheTableKeeps() {
        engine.execute("CREATE ICEBERG TABLE ip_alter (a INT)");
        engine.execute("ALTER ICEBERG TABLE ip_alter SET TARGET_FILE_SIZE = '64MB'");
        assertEngineAnswer("TARGET_FILE_SIZE|64MB|TABLE", shown("TARGET_FILE_SIZE", "ip_alter"));
        engine.execute("ALTER ICEBERG TABLE ip_alter UNSET TARGET_FILE_SIZE");
        assertEngineAnswer("TARGET_FILE_SIZE|AUTO|", shown("TARGET_FILE_SIZE", "ip_alter"));
    }

    @Test
    public void theyComeBackFromASnapshotAndFromTheLog() throws Exception {
        for (final String wal : new String[] {"false", "true"}) {
            final Path data = directory.resolve("wal-" + wal);
            Files.createDirectories(data.resolve("stages"));
            final DatabaseEngine first = open(data, wal);
            first.execute("CREATE DATABASE ip_db");
            first.execute("CREATE ICEBERG TABLE ip_db.public.ip_kept (a INT) CATALOG = 'SNOWFLAKE'");
            first.execute("ALTER ICEBERG TABLE ip_db.public.ip_kept SET TARGET_FILE_SIZE = '16MB'");
            first.shutdown();
            final DatabaseEngine second = open(data, wal);
            try {
                assertEquals("CATALOG|SNOWFLAKE|TABLE", rowOf(second, "CATALOG"), "wal " + wal);
                assertEquals("TARGET_FILE_SIZE|16MB|TABLE", rowOf(second, "TARGET_FILE_SIZE"), "wal " + wal);
            } finally {
                second.shutdown();
            }
        }
    }

    private static DatabaseEngine open(final Path data, final String wal) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, wal);
        return new DatabaseEngine(config);
    }

    private static String rowOf(final DatabaseEngine engine, final String parameter) {
        final List<Row> rows = engine.execute("SHOW PARAMETERS LIKE '" + parameter + "' IN TABLE ip_db.public.ip_kept")
            .getResultSets().get(0).getRows();
        assertEquals(1, rows.size(), parameter);
        final Row row = rows.get(0);
        return row.getValue(0) + "|" + row.getValue(1) + "|" + row.getValue(3);
    }
}
