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
package dev.frostlake.transaction;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * How an engine applies changes - buffered until COMMIT or written at once - and whether its sessions compute
 * beside each other are settled when it starts. A property set on its configuration afterwards changes neither, in
 * any part of the engine: the parts that undo a failed statement and the parts that write go on agreeing, so a
 * statement that fails inside a transaction leaves none of its rows, and another session reads nothing uncommitted.
 */
public class ApplyModeFixedAtStartTest {

    private ConcurrentDatabaseEngine engine;
    private SessionContext writer;
    private SessionContext reader;

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        writer = engine.createSession();
        reader = engine.createSession();
        engine.execute("CREATE DATABASE am_db", writer);
        engine.execute("USE SCHEMA am_db.public", writer);
        engine.execute("USE SCHEMA am_db.public", reader);
        engine.execute("CREATE TABLE t (id INT NOT NULL)", writer);
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private String rows(final SessionContext session) {
        final ResultSet rows = engine.executeQuery("SELECT id FROM t ORDER BY id", session);
        final StringBuilder out = new StringBuilder();
        while (rows.next()) {
            out.append(out.length() == 0 ? "" : ",").append(rows.getValue(0));
        }
        return out.toString();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aPropertySetAfterTheStartChangesNoPartOfTheEngine(final boolean parallelWrites) {
        start(parallelWrites);
        engine.getEngine().getConfig().setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, "false");
        engine.getEngine().getConfig().setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES,
            String.valueOf(!parallelWrites));
        engine.execute("BEGIN", writer);
        engine.execute("INSERT INTO t VALUES (1)", writer);
        // Still buffered: another session reads nothing of the open transaction.
        assertEquals("", rows(reader));
        // A statement that fails after it has buffered a row leaves none.
        assertEquals("DML operation to table T failed on column ID with error: NULL result in a non-nullable column",
            assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.execute(
                        "INSERT INTO t SELECT IFF(seq4() = 0, 2, NULL) FROM TABLE(GENERATOR(ROWCOUNT => 2))", writer);
                }
            }).getMessage());
        assertEquals("1", rows(writer));
        engine.execute("COMMIT", writer);
        assertEquals("1", rows(reader));
        engine.execute("BEGIN", writer);
        engine.execute("INSERT INTO t VALUES (3)", writer);
        engine.execute("ROLLBACK", writer);
        assertEquals("1", rows(reader));
    }
}
