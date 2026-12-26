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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.SnapshotSequence;
import dev.frostlake.stream.StreamManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A transaction that begins while another session's commit over several tables is applied reads all of its changes from
 * the tables' streams, or none of them.
 */
public class CommitStreamNumberTest {

    private DatabaseEngine engine;
    private final List<Long> beginnings = new ArrayList<Long>();

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        for (final String table : new String[] {"a", "b"}) {
            engine.execute("CREATE TABLE " + table + " (k INT)");
            engine.execute("CREATE STREAM s_" + table + " ON TABLE " + table);
        }
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private Stream stream(final String name) {
        return engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getStream(name);
    }

    @Test
    public void aCommitsChangesShareOneNumber() {
        // A transaction draws its number as it begins: here one begins after every change the commit applies.
        engine.getTransactionManager().setStreamManager(new StreamManager(engine.getCatalog()) {
            @Override
            public void trackInsert(final List<Stream> capturing, final String table, final Row row,
                                    final long rowId) {
                super.trackInsert(capturing, table, row, rowId);
                beginnings.add(Long.valueOf(SnapshotSequence.mark()));
            }
        });
        engine.execute("BEGIN");
        engine.execute("INSERT INTO a VALUES (1), (2)");
        engine.execute("INSERT INTO b VALUES (1), (2)");
        engine.execute("COMMIT");
        assertEquals(4, beginnings.size());
        for (final Long began : beginnings) {
            assertEquals(2L, stream("S_A").recordsBefore(began.longValue()), "the first table's");
            assertEquals(2L, stream("S_B").recordsBefore(began.longValue()), "the second's");
        }
        assertEquals(0L, stream("S_A").recordsBefore(beginnings.get(0).longValue() - 2L), "before the commit");
    }
}
