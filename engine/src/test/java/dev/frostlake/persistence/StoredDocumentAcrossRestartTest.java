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
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;
import dev.frostlake.values.CompactNodes;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stored documents across a clone, a snapshot and a restart: they answer what they answered, a restart that runs the
 * statements again holds each document's tree alone and a derived row's part shared as before, and a document read
 * back from a snapshot holds its text until its tree is read.
 */
public class StoredDocumentAcrossRestartTest {

    private static final String CHECK = """
        SELECT COUNT(*), COUNT(DISTINCT doc), MIN(doc:reading.id::VARCHAR), MAX(LENGTH(TO_JSON(doc))),
               SUM(doc:reading.scores[0]::INT), COUNT_IF(d.part = t.doc:reading)
        FROM d.PUBLIC.t t JOIN d.PUBLIC.derived d ON d.id = t.id
        """;

    private static final String EXPECTED = "12, 12, reading-0, 172, 66, 12";

    private Path dir;

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("stored_documents_");
        Files.createDirectories(dir.resolve("stages"));
    }

    @AfterEach
    public void tearDown() {
        deleteRecursively(dir.toFile());
    }

    private static void deleteRecursively(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    private EngineConfig walConfig() {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return cfg;
    }

    private static void fill(final DatabaseEngine engine) {
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (id INT, doc VARIANT)");
        engine.execute("""
            INSERT INTO d.PUBLIC.t
            SELECT SEQ4(), PARSE_JSON('{"action": "UPDATE", "reading": {"id": "reading-' || SEQ4()
                || '", "state": "ACTIVE", "origin": {"vendor": "a vendor of probes", "probe": null},'
                || ' "scores": [' || SEQ4() || ', 2.5], "seen": "2024-11-18T00:00:03.384Z"}}')
            FROM TABLE(GENERATOR(ROWCOUNT => 12))
            """);
        engine.execute("CREATE TABLE d.PUBLIC.derived AS SELECT id, doc:reading::OBJECT AS part FROM d.PUBLIC.t");
    }

    private static String answer(final DatabaseEngine engine) {
        final StringBuilder cells = new StringBuilder();
        for (final Object value : engine.executeQuery(CHECK).getRows().get(0).getValues()) {
            cells.append(cells.length() > 0 ? ", " : "").append(value);
        }
        return cells.toString();
    }

    private static List<Row> stored(final DatabaseEngine engine, final String table) {
        return engine.getStorageEngine().getTableStorage("D.PUBLIC." + table).scan();
    }

    private static void assertHeldOnceAndShared(final DatabaseEngine engine) {
        final List<Row> documents = stored(engine, "T");
        final List<Row> derived = stored(engine, "DERIVED");
        assertEquals(12, documents.size());
        for (int row = 0; row < documents.size(); row++) {
            final VariantValue document = (VariantValue) documents.get(row).getValue(1);
            final VariantValue part = (VariantValue) derived.get(row).getValue(1);
            assertTrue(document.holdsTreeAlone(), "row " + row);
            assertTrue(part.holdsTreeAlone(), "row " + row);
            assertSame(document.node().get("reading"), part.node(), "row " + row);
            assertTrue(CompactNodes.shareKeys(document.node(),
                ((VariantValue) documents.get(0).getValue(1)).node()), "row " + row);
        }
    }

    @Test
    public void aRestartThatRunsTheStatementsAgainHoldsEachDocumentOnce() {
        final DatabaseEngine engine = new DatabaseEngine(walConfig());
        try {
            fill(engine);
            assertEquals(EXPECTED, answer(engine));
            assertHeldOnceAndShared(engine);
        } finally {
            engine.shutdown();
        }
        final DatabaseEngine recovered = new DatabaseEngine(walConfig());
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            assertHeldOnceAndShared(recovered);
            assertEquals(EXPECTED, answer(recovered));
            assertHeldOnceAndShared(recovered);
        } finally {
            recovered.shutdown();
        }
    }

    @Test
    public void aCloneAndASnapshotAnswerTheSameAndHoldTheTextUntilTheTreeIsRead() throws Exception {
        final DatabaseEngine original = new DatabaseEngine();
        try {
            fill(original);
            assertEquals(EXPECTED, answer(original));
            final DatabaseEngine clone = original.cloneInstance();
            try {
                assertEquals(EXPECTED, answer(clone));
            } finally {
                clone.shutdown();
            }
            original.checkpointStateTo(dir.resolve("snapshot"));
            assertHeldOnceAndShared(original);
        } finally {
            original.shutdown();
        }
        final DatabaseEngine restored = new DatabaseEngine();
        try {
            restored.restoreStateFrom(dir.resolve("snapshot"));
            final VariantValue first = (VariantValue) stored(restored, "T").get(0).getValue(1);
            assertFalse(first.holdsTreeAlone());
            assertEquals(EXPECTED, answer(restored));
            assertTrue(CompactNodes.isShaped(first.node()));
            assertTrue(CompactNodes.shareKeys(first.node(),
                ((VariantValue) stored(restored, "T").get(1).getValue(1)).node()));
        } finally {
            restored.shutdown();
        }
    }

    @Test
    public void aRestartFromACheckpointAnswersTheSame() {
        final DatabaseEngine engine = new DatabaseEngine(walConfig());
        try {
            fill(engine);
            engine.checkpoint();
        } finally {
            engine.shutdown();
        }
        final DatabaseEngine recovered = new DatabaseEngine(walConfig());
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            assertEquals(EXPECTED, answer(recovered));
        } finally {
            recovered.shutdown();
        }
    }
}
