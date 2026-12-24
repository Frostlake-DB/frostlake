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

package dev.frostlake.storage;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a plan asks of a table's every row is read once for a state of the rows and kept with them
 * ({@link TableStorage#columnFact}): asked again while nothing was written it is answered without a row read, a
 * write makes the next asking read again, and what was read while the rows were being written is answered and
 * not kept. The table keeps a bounded number of facts, a few for each of its columns among them, and they go with
 * it.
 */
public class TableStorageColumnFactTest {

    private DatabaseEngine engine;
    private int reads;

    @BeforeEach
    public void createTheTable() {
        engine = new DatabaseEngine();
        run("CREATE DATABASE fact_db");
        run("USE DATABASE fact_db");
        run("CREATE SCHEMA fact_schema");
        run("USE SCHEMA fact_schema");
        run("CREATE TABLE held (k INT)");
        run("INSERT INTO held VALUES (1), (2), (3)");
        reads = 0;
    }

    @AfterEach
    public void shutTheEngineDown() {
        engine.shutdown();
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private TableStorage storage() {
        return engine.getStorageEngine().getTableStorage("FACT_DB.FACT_SCHEMA.HELD");
    }

    /** Counts the rows, and how often it is asked to. */
    private ColumnFactReader<Integer> counted() {
        return new ColumnFactReader<Integer>() {
            @Override
            public Integer read(final List<Row> rows) {
                reads++;
                return Integer.valueOf(rows.size());
            }
        };
    }

    @Test
    public void aFactIsReadOnceUntilTheRowsAreWritten() {
        final long drawn = TableStorage.factsDrawn();
        assertEquals(Integer.valueOf(3), storage().columnFact("rows", counted()));
        assertEquals(Integer.valueOf(3), storage().columnFact("rows", counted()));
        assertEquals(Integer.valueOf(3), storage().columnFact("rows", counted()));
        assertEquals(1, reads);
        assertEquals(drawn + 1, TableStorage.factsDrawn());

        run("INSERT INTO held VALUES (4)");
        assertEquals(Integer.valueOf(4), storage().columnFact("rows", counted()));
        assertEquals(Integer.valueOf(4), storage().columnFact("rows", counted()));
        assertEquals(2, reads);

        run("UPDATE held SET k = k + 10 WHERE k = 4");
        assertEquals(Integer.valueOf(4), storage().columnFact("rows", counted()));
        assertEquals(3, reads);
        run("DELETE FROM held WHERE k = 14");
        assertEquals(Integer.valueOf(3), storage().columnFact("rows", counted()));
        assertEquals(4, reads);
        run("ALTER TABLE held ADD COLUMN more INT");
        assertEquals(Integer.valueOf(3), storage().columnFact("rows", counted()));
        assertEquals(5, reads);
        run("TRUNCATE TABLE held");
        assertEquals(Integer.valueOf(0), storage().columnFact("rows", counted()));
        assertEquals(Integer.valueOf(0), storage().columnFact("rows", counted()));
        assertEquals(6, reads);
    }

    @Test
    public void eachQuestionIsKeptByItsOwnText() {
        assertEquals(Integer.valueOf(3), storage().columnFact("rows", counted()));
        assertEquals(Integer.valueOf(3), storage().columnFact("rows again", counted()));
        assertEquals(2, reads);
        assertEquals(Integer.valueOf(3), storage().columnFact("rows", counted()));
        assertEquals(Integer.valueOf(3), storage().columnFact("rows again", counted()));
        assertEquals(2, reads);
    }

    @Test
    public void aFactThatIsNullIsKeptToo() {
        final ColumnFactReader<Object> nothing = new ColumnFactReader<Object>() {
            @Override
            public Object read(final List<Row> rows) {
                reads++;
                return null;
            }
        };
        assertNull(storage().columnFact("nothing", nothing));
        assertNull(storage().columnFact("nothing", nothing));
        assertEquals(1, reads);
    }

    @Test
    public void aFactReadWhileTheRowsAreWrittenIsAnsweredAndNotKept() {
        final ColumnFactReader<Integer> writtenBeside = new ColumnFactReader<Integer>() {
            @Override
            public Integer read(final List<Row> rows) {
                reads++;
                if (reads == 1) {
                    // Another statement's write lands while this one reads the rows it was handed.
                    run("INSERT INTO held VALUES (99)");
                }
                return Integer.valueOf(rows.size());
            }
        };
        assertEquals(Integer.valueOf(3), storage().columnFact("rows", writtenBeside), "the rows as they were handed");
        assertEquals(Integer.valueOf(4), storage().columnFact("rows", writtenBeside), "read again, not kept");
        assertEquals(Integer.valueOf(4), storage().columnFact("rows", writtenBeside));
        assertEquals(2, reads);
    }

    @Test
    public void nothingIsKeptWhileAStatementAppliesItsChanges() {
        final TableStorage storage = storage();
        storage.beginApply();
        try {
            assertEquals(Integer.valueOf(3), storage.columnFact("rows", counted()));
            assertEquals(Integer.valueOf(3), storage.columnFact("rows", counted()));
            assertEquals(2, reads);
        } finally {
            storage.endApply();
        }
        assertEquals(Integer.valueOf(3), storage.columnFact("rows", counted()));
        assertEquals(Integer.valueOf(3), storage.columnFact("rows", counted()));
        assertEquals(3, reads);
    }

    @Test
    public void aTableKeepsABoundedNumberOfFacts() {
        final TableStorage storage = storage();
        for (int i = 0; i < 200; i++) {
            assertEquals(Integer.valueOf(3), storage.columnFact("question " + i, counted()));
        }
        assertEquals(200, reads);
        assertEquals(Integer.valueOf(3), storage.columnFact("question 199", counted()));
        assertEquals(200, reads, "a fact asked for lately is still kept");
        assertEquals(Integer.valueOf(3), storage.columnFact("question 0", counted()));
        assertEquals(201, reads, "the table started afresh once it held its bound, and the first fact went");
    }

    @Test
    public void aWideTableKeepsAFewFactsOfEachColumn() {
        final StringBuilder columns = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            columns.append(i == 0 ? "" : ", ").append('c').append(i).append(" INT");
        }
        run("CREATE TABLE wide (" + columns + ")");
        run("INSERT INTO wide (c0) VALUES (1)");
        final TableStorage wide = engine.getStorageEngine().getTableStorage("FACT_DB.FACT_SCHEMA.WIDE");
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < 60; i++) {
                for (int kind = 0; kind < 4; kind++) {
                    assertEquals(Integer.valueOf(1), wide.columnFact("kind " + kind + " of column " + i, counted()));
                }
            }
        }
        assertEquals(240, reads, "four facts of each of sixty columns are kept together");
    }

    @Test
    public void theFactsGoWithTheTable() {
        final TableStorage first = storage();
        assertEquals(Integer.valueOf(3), first.columnFact("rows", counted()));
        run("CREATE OR REPLACE TABLE held (k INT)");
        final TableStorage second = storage();
        assertNotSame(first, second);
        assertEquals(Integer.valueOf(0), second.columnFact("rows", counted()));
        assertEquals(2, reads);
        run("DROP TABLE held");
        run("CREATE TABLE held (k INT)");
        run("INSERT INTO held VALUES (7)");
        assertEquals(Integer.valueOf(1), storage().columnFact("rows", counted()));
        assertEquals(3, reads);
    }
}
