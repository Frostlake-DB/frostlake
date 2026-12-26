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

package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The comparison the suite can be run with finds what a checkpoint of the new rows alone cannot keep: a stored row
 * whose value was changed in place after a checkpoint had written it.
 */
public class CheckpointReadBackTest {

    @TempDir
    Path dir;

    private String before;
    private CheckpointEngine files;

    @BeforeEach
    public void setUp() {
        before = System.setProperty(CheckpointStore.READ_BACK, "true");
        files = new CheckpointEngine(dir);
    }

    @AfterEach
    public void tearDown() {
        if (before == null) {
            System.clearProperty(CheckpointStore.READ_BACK);
        } else {
            System.setProperty(CheckpointStore.READ_BACK, before);
        }
        files.stopAll();
    }

    @Test
    public void aRowChangedInPlaceIsFound() throws IOException {
        final DatabaseEngine engine = files.start();
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT, s VARCHAR)");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1, 'a'), (2, 'b')");
        assertEquals(2, files.checkpoint(engine));
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (3, 'c')");
        assertEquals(1, files.checkpoint(engine));
        engine.getStorageEngine().getTableStorage("D.PUBLIC.T").getRow(1).setValue(1, "changed");
        final AssertionError found = assertThrows(AssertionError.class, new Executable() {
            @Override
            public void execute() {
                engine.checkpoint();
            }
        });
        assertEquals("Table T holds [2, changed] as row 1 and the checkpoint [2, b] as row 1", found.getMessage());
        engine.getStorageEngine().getTableStorage("D.PUBLIC.T").getRow(1).setValue(1, "b");
    }
}
