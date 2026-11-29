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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * A Python handler the catalog holds is not run by an engine under {@code host.lockdown}: the function that writes
 * a file of the host while the engine is open is refused once it is locked down, and writes nothing.
 */
public class PythonHostLockdownTest {

    @TempDir
    private Path work;

    private EngineConfig config;
    private DatabaseEngine engine;

    @BeforeEach
    public void startEngine() {
        config = new EngineConfig();
        engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE LOCK_DB");
        engine.execute("USE SCHEMA LOCK_DB.PUBLIC");
        engine.execute("""
            CREATE FUNCTION WRITE_IT(P VARCHAR) RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.12'
            HANDLER = 'w' AS $$
            def w(p):
                with open(p, 'w') as out:
                    out.write('x')
                return 'written'
            $$""");
    }

    @AfterEach
    public void stopEngine() {
        engine.shutdown();
    }

    @Test
    public void aHandlerTheCatalogHoldsIsNotRun() {
        final Path open = work.resolve("while-open");
        assertTrue(engine.execute("SELECT WRITE_IT('" + open + "')").isSuccess());
        assertTrue(Files.exists(open), "the handler reaches the host while the engine is open");
        final Path locked = work.resolve("while-locked");
        config.setProperty(EngineConfig.PROP_HOST_LOCKDOWN, "true");
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("SELECT WRITE_IT('" + locked + "')");
            }
        });
        assertTrue(refused.getMessage().contains("LANGUAGE PYTHON handlers are refused on this server: host.lockdown"
            + " is on"), refused.getMessage());
        assertFalse(Files.exists(locked), "the handler wrote nothing");
    }
}
