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
package dev.frostlake.rt.py;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.config.InMemoryS3ObjectSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A Python routine's import on an S3-backed stage is fetched into its import directory through the engine's S3
 * resolver ({@code stage.s3.fetch}), as a Java routine's jar import is, so a model kept in a bucket is read by the
 * handler at run time.
 */
public class PythonImportsFromS3Test {

    @TempDir
    Path root;

    private DatabaseEngine engine;

    @BeforeEach
    public void emptyBucket() {
        InMemoryS3ObjectSource.reset();
    }

    @AfterEach
    public void tearDown() {
        InMemoryS3ObjectSource.reset();
        if (engine != null) {
            engine.shutdown();
        }
    }

    @Test
    public void aModelOnAnS3StageIsFetchedAndRead() {
        InMemoryS3ObjectSource.put("b", "load/models/m.sav", "model-bytes");
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_STAGE_S3_LOCAL_ROOT, root.toString());
        settings.setProperty(EngineConfig.PROP_STAGE_S3_LOCAL_MAPPINGS, "");
        settings.setProperty(EngineConfig.PROP_STAGE_S3_FETCH, "true");
        engine = new DatabaseEngine(new EngineConfig(settings));
        engine.execute("CREATE DATABASE test_db");
        engine.execute("USE SCHEMA test_db.public");
        engine.execute("CREATE STAGE s3st URL = 's3://b/load/'");
        engine.execute("CREATE OR REPLACE FUNCTION model() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.11'"
            + " IMPORTS = ('@s3st/models/m.sav') HANDLER = 'h' AS $$\n"
            + "import os, sys\n"
            + "def h():\n"
            + "    return open(os.path.join(sys._xoptions['snowflake_import_directory'], 'm.sav')).read()\n$$");
        assertEquals("model-bytes", String.valueOf(engine.executeQuery("SELECT model()").getRows().get(0)
            .getValue(0)));
    }
}
