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
import dev.frostlake.metastore.model.ChangeType;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamRecord;
import dev.frostlake.storage.RowsLocked;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DML statement that reads a table's stream beside other sessions' statements: where the stream was moved on or
 * took a change between the statement's read and the moment it holds the data alone, what it computed is dropped
 * and it runs again over the stream as it stands then. The other session is played here by the gate itself, which
 * changes the stream as it takes the data.
 */
public class OptimisticStreamReadTest {

    private static final int UNTOUCHED = 0;
    private static final int CONSUMED = 1;
    private static final int CAPTURED = 2;

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE src (k INT)");
        engine.execute("CREATE STREAM s ON TABLE src");
        engine.execute("CREATE TABLE tgt (k INT)");
        engine.execute("INSERT INTO src VALUES (1), (2)");
    }

    @AfterEach
    public void tearDown() {
        OptimisticWrite.end();
        engine.shutdown();
    }

    private Stream stream() {
        return engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getStream("S");
    }

    /** A gate that changes the stream once, as the statement first takes the data. */
    private OptimisticWriteGate gate(final int change) {
        return new OptimisticWriteGate() {
            private boolean exclusive;

            @Override
            public void holdDataShared() {
                // No other session runs beside this test's statements.
            }

            @Override
            public void releaseDataShared() {
                // Nothing was taken.
            }

            @Override
            public void takeExclusiveOver(final RowsToHold rows, final Set<RowsLocked> read) {
                takeExclusive();
            }

            @Override
            public void takeExclusive() {
                if (!exclusive && change == CONSUMED) {
                    stream().consume();
                } else if (!exclusive && change == CAPTURED) {
                    final List<Object> values = new ArrayList<Object>();
                    values.add(Long.valueOf(3));
                    stream().addRecord(new StreamRecord(values, ChangeType.INSERT, false, 3L, "SRC", 0L));
                }
                exclusive = true;
            }

            @Override
            public boolean isExclusive() {
                return exclusive;
            }
        };
    }

    private long number(final String sql) {
        return ((Number) engine.executeQuery(sql).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void anUntouchedStreamKeepsWhatTheStatementComputed() {
        final OptimisticWriteGate gate = gate(UNTOUCHED);
        OptimisticWrite.begin(gate);
        engine.execute("INSERT INTO tgt SELECT k FROM s");
        OptimisticWrite.end();
        assertTrue(gate.isExclusive(), "the statement took the data before it committed");
        assertEquals(2L, number("SELECT COUNT(*) FROM tgt"));
        assertEquals(0L, number("SELECT COUNT(*) FROM s"), "the statement moved the stream on");
    }

    @Test
    public void aStreamMovedOnMeanwhileIsReadAgain() {
        OptimisticWrite.begin(gate(CONSUMED));
        engine.execute("INSERT INTO tgt SELECT k FROM s");
        OptimisticWrite.end();
        assertEquals(0L, number("SELECT COUNT(*) FROM tgt"),
            "the changes another statement consumed were stored a second time");
    }

    @Test
    public void aChangeCapturedMeanwhileIsReadWithTheRest() {
        OptimisticWrite.begin(gate(CAPTURED));
        engine.execute("INSERT INTO tgt SELECT k FROM s");
        OptimisticWrite.end();
        assertEquals(6L, number("SELECT SUM(k) FROM tgt"), "the statement ran again over the stream as it stood");
        assertEquals(0L, number("SELECT COUNT(*) FROM s"), "the change stayed in no stream and no table");
    }

    @Test
    public void anUpdateFromAStreamMovedOnMeanwhileChangesNothing() {
        engine.execute("INSERT INTO tgt VALUES (1), (2)");
        OptimisticWrite.begin(gate(CONSUMED));
        engine.execute("UPDATE tgt SET k = k + 100 WHERE k IN (SELECT k FROM s)");
        OptimisticWrite.end();
        assertEquals(3L, number("SELECT SUM(k) FROM tgt"));
    }
}
