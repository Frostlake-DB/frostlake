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
package dev.frostlake.stream;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A table renamed, moved or swapped re-spells the source of the streams that read it and writes no other stream: a
 * statement that changes one database's table may hold that database alone, and the streams of the other databases
 * are read beside it. A stream of another database that does read the table follows it as before.
 *
 * <p>The writes are counted by a stream of the test's own, so the class is embedded-only.
 */
public class RenameWritesOnlyMovedStreamsTest {

    private DatabaseEngine engine;
    private final AtomicInteger writes = new AtomicInteger();

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new DatabaseEngine(new EngineConfig(properties));
        engine.execute("CREATE DATABASE held_db");
        engine.execute("CREATE TABLE held_db.public.a (id INT)");
        engine.execute("CREATE TABLE held_db.public.b (id INT)");
        engine.execute("CREATE DATABASE other_db");
        engine.execute("CREATE TABLE other_db.public.t (id INT)");
        engine.execute("CREATE TABLE other_db.public.u (id INT)");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** A stream of the other database on a table, whose every re-spelling is counted. */
    private Stream counted(final String source) {
        final Stream stream = new Stream("S", source, StreamType.STANDARD) {
            @Override
            public void setSourceTableName(final String sourceTableName) {
                writes.incrementAndGet();
                super.setSourceTableName(sourceTableName);
            }
        };
        final Schema home = engine.getCatalog().getDatabase("OTHER_DB").getSchema("PUBLIC");
        home.addStream(stream);
        return stream;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamThatReadsNoneOfTheStatementsTablesIsNotWritten(final boolean parallelWrites) {
        start(parallelWrites);
        final Stream stream = counted("T");
        engine.execute("ALTER TABLE held_db.public.a RENAME TO held_db.public.c");
        engine.execute("ALTER TABLE held_db.public.c SWAP WITH held_db.public.b");
        engine.execute("ALTER TABLE other_db.public.u RENAME TO other_db.public.w");
        engine.execute("CREATE SCHEMA held_db.s2");
        engine.execute("ALTER TABLE held_db.public.b RENAME TO held_db.s2.b");
        engine.execute("ALTER SCHEMA held_db.s2 RENAME TO s3");
        engine.execute("ALTER DATABASE held_db RENAME TO held2_db");
        assertEquals(0, writes.get());
        assertEquals("T", stream.getSourceTableName());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamFollowsItsOwnTable(final boolean parallelWrites) {
        start(parallelWrites);
        final Stream stream = counted("T");
        engine.execute("ALTER TABLE other_db.public.t RENAME TO other_db.public.t2");
        assertEquals("T2", stream.getSourceTableName());
        assertEquals(1, writes.get());
        engine.execute("ALTER TABLE other_db.public.t2 SWAP WITH other_db.public.u");
        assertEquals("U", stream.getSourceTableName());
        assertEquals(2, writes.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamOfAnotherDatabaseFollowsTheTableItReads(final boolean parallelWrites) {
        start(parallelWrites);
        final Stream stream = counted("HELD_DB.PUBLIC.A");
        engine.execute("ALTER TABLE held_db.public.a RENAME TO held_db.public.c");
        assertEquals("HELD_DB.PUBLIC.C", stream.getSourceTableName());
        engine.execute("ALTER TABLE held_db.public.c SWAP WITH held_db.public.b");
        assertEquals("HELD_DB.PUBLIC.B", stream.getSourceTableName());
        assertEquals(2, writes.get());
    }
}
