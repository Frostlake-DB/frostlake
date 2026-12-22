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

package dev.frostlake.dml;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A table's COPY load history follows it through ALTER TABLE … RENAME TO and a move to another schema: the files its
 * own stage carried along are the files it already loaded, and a COPY of the renamed table skips them (live-verified
 * for a rename; COPY is not run on the account by this suite, so this is the engine's own check of that measurement).
 */
public class CopyLoadHistoryFollowsRenameTest {

    @TempDir
    Path dir;

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() throws IOException {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, Files.createDirectories(dir.resolve("stages"))
            .toString());
        engine = new DatabaseEngine(cfg);
        engine.execute("CREATE DATABASE d");
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("CREATE SCHEMA d.other");
        engine.execute("USE SCHEMA d.PUBLIC");
        final Path file = Files.createDirectories(dir.resolve("local")).resolve("h1.csv");
        Files.write(file, "1,a\n".getBytes(StandardCharsets.UTF_8));
        engine.execute("CREATE TABLE lh (a INT, b VARCHAR)");
        engine.execute("PUT 'file://" + file + "' @%lh AUTO_COMPRESS = FALSE");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private String copy(final String table) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery("COPY INTO " + table + " FILE_FORMAT = (TYPE = CSV)").getRows()) {
            out.append(out.length() == 0 ? "" : " ;; ").append(row.getValue(0));
            if (row.getValues().size() > 1) {
                out.append('|').append(row.getValue(1));
            }
        }
        return out.toString();
    }

    private long count(final String table) {
        return ((Number) engine.executeQuery("SELECT COUNT(*) FROM " + table).getRows().get(0).getValue(0)).longValue();
    }

    @Test
    public void aRenamedTableSkipsTheFilesItLoaded() {
        assertEquals("h1.csv|LOADED", copy("lh"));
        engine.execute("ALTER TABLE lh RENAME TO lh2");
        assertEquals("Copy executed with 0 files processed.", copy("lh2"));
        assertEquals(1L, count("lh2"));
    }

    @Test
    public void aTableMovedToAnotherSchemaSkipsTheFilesItLoaded() {
        assertEquals("h1.csv|LOADED", copy("lh"));
        engine.execute("ALTER TABLE lh RENAME TO d.other.lh3");
        assertEquals("Copy executed with 0 files processed.", copy("d.other.lh3"));
        assertEquals(1L, count("d.other.lh3"));
    }

    private String copyFrom(final String table, final String stage) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery("COPY INTO " + table + " FROM " + stage
                + " FILE_FORMAT = (TYPE = CSV)").getRows()) {
            out.append(out.length() == 0 ? "" : " ;; ").append(row.getValue(0));
            if (row.getValues().size() > 1) {
                out.append('|').append(row.getValue(1));
            }
        }
        return out.toString();
    }

    /** A named internal stage with one file, loaded once into a table of the schema. */
    private void loadFromNamedStage() {
        engine.execute("CREATE STAGE ns");
        engine.execute("PUT 'file://" + dir.resolve("local").resolve("h1.csv") + "' @ns AUTO_COMPRESS = FALSE");
        engine.execute("CREATE TABLE nt (a INT, b VARCHAR)");
        assertEquals("ns/h1.csv|LOADED", copyFrom("nt", "@ns"));
    }

    @Test
    public void aRenamedStagesFilesStayLoaded() {
        loadFromNamedStage();
        engine.execute("ALTER STAGE ns RENAME TO ns2");
        assertEquals("Copy executed with 0 files processed.", copyFrom("nt", "@ns2"));
        assertEquals(1L, count("nt"));
        // A stage that takes the old name is another stage: its file of the same name is loaded.
        engine.execute("CREATE STAGE ns");
        engine.execute("PUT 'file://" + dir.resolve("local").resolve("h1.csv") + "' @ns AUTO_COMPRESS = FALSE");
        assertEquals("ns/h1.csv|LOADED", copyFrom("nt", "@ns"));
        assertEquals(2L, count("nt"));
    }

    @Test
    public void aStageMovedToAnotherSchemaKeepsItsFilesLoaded() {
        loadFromNamedStage();
        engine.execute("ALTER STAGE ns RENAME TO d.other.ns3");
        assertEquals("Copy executed with 0 files processed.", copyFrom("nt", "@d.other.ns3"));
        assertEquals(1L, count("nt"));
    }

    @Test
    public void aRenamedSchemasStageFilesStayLoaded() {
        loadFromNamedStage();
        engine.execute("USE SCHEMA d.other");
        engine.execute("ALTER SCHEMA d.PUBLIC RENAME TO pub2");
        assertEquals("Copy executed with 0 files processed.", copyFrom("d.pub2.nt", "@d.pub2.ns"));
        assertEquals(1L, count("d.pub2.nt"));
    }

    @Test
    public void aRenamedDatabasesStageFilesStayLoaded() {
        loadFromNamedStage();
        engine.execute("ALTER DATABASE d RENAME TO d2");
        assertEquals("Copy executed with 0 files processed.", copyFrom("d2.PUBLIC.nt", "@d2.PUBLIC.ns"));
        assertEquals(1L, count("d2.PUBLIC.nt"));
    }
}
