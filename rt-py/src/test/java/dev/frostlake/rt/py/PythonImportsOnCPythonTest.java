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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A Python routine's IMPORTS on the CPython backend, as on GraalPy: a model file read through
 * {@code sys._xoptions['snowflake_import_directory']} at module level, and a package imported from a zip import; and a
 * staged file read through Snowpark's SnowflakeFile.
 */
public class PythonImportsOnCPythonTest {

    private static final String EXECUTABLE = System.getProperty(PythonInterpreter.PROP_EXECUTABLE, "python3");

    private DatabaseEngine engine;

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private static boolean cpythonRuns() {
        try {
            final Process check = new ProcessBuilder(EXECUTABLE, "-c", "pass").start();
            return check.waitFor(60, TimeUnit.SECONDS) && check.exitValue() == 0;
        } catch (final IOException missing) {
            return false;
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void put(final String stage, final String name, final byte[] content) throws IOException {
        final Path dir = Files.createTempDirectory("fl_stage_put");
        final Path file = dir.resolve(name);
        try {
            Files.write(file, content);
            engine.execute("PUT file://" + file.toAbsolutePath() + " @" + stage + " AUTO_COMPRESS=FALSE");
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    private static byte[] zip() throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry("zpkg/__init__.py"));
            out.write("W = 100\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return bytes.toByteArray();
    }

    @Test
    public void aModelIsReadAtModuleLevelAndAZipIsImportable() throws IOException {
        assumeTrue(cpythonRuns(), "needs the CPython interpreter " + EXECUTABLE);
        final Properties settings = new Properties();
        settings.setProperty(PythonInterpreter.PROP_RUNTIME, "cpython");
        settings.setProperty(PythonInterpreter.PROP_EXECUTABLE, EXECUTABLE);
        engine = new DatabaseEngine(new EngineConfig(settings));
        engine.execute("CREATE DATABASE test_db");
        engine.execute("USE SCHEMA test_db.public");
        engine.execute("CREATE STAGE st");
        put("st/models", "m.txt", "model-v1".getBytes(StandardCharsets.UTF_8));
        put("st", "pz.zip", zip());
        engine.execute("""
            CREATE OR REPLACE FUNCTION at_module() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.12'
            IMPORTS = ('@st/models/m.txt', '@st/pz.zip') HANDLER = 'h' AS $$
            import os, sys, zpkg
            d = sys._xoptions['snowflake_import_directory']
            model = open(os.path.join(d, 'm.txt')).read()
            def h():
                return model + '|' + str(zpkg.W)
            $$""");
        assertEquals("model-v1|100", String.valueOf(engine.executeQuery("SELECT at_module()").getRows().get(0)
            .getValue(0)));
    }

    @Test
    public void aStagedFileIsReadThroughSnowflakeFile() throws IOException {
        assumeTrue(cpythonRuns(), "needs the CPython interpreter " + EXECUTABLE);
        final Properties settings = new Properties();
        settings.setProperty(PythonInterpreter.PROP_RUNTIME, "cpython");
        settings.setProperty(PythonInterpreter.PROP_EXECUTABLE, EXECUTABLE);
        engine = new DatabaseEngine(new EngineConfig(settings));
        engine.execute("CREATE DATABASE test_db");
        engine.execute("USE SCHEMA test_db.public");
        engine.execute("CREATE STAGE st");
        put("st", "a.txt", "hello-top".getBytes(StandardCharsets.UTF_8));
        engine.execute("""
            CREATE OR REPLACE FUNCTION read_it() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.12'
            HANDLER = 'h' AS $$
            from snowflake.snowpark.files import SnowflakeFile
            def h():
                return SnowflakeFile.open('@st/a.txt', require_scoped_url=False).read()
            $$""");
        assertEquals("hello-top", String.valueOf(engine.executeQuery("SELECT read_it()").getRows().get(0)
            .getValue(0)));
    }
}
