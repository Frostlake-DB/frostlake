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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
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
 * A COPY inside a transaction still open, and the stage it read renamed meanwhile by another session: the stage's
 * files go with the stage, so the files the transaction loaded stay loaded where they are now. The transaction's own
 * next COPY skips them, and once it commits so does everyone's; a rollback forgets them, and the next COPY loads them
 * again. A schema's rename carries its stages the same way.
 */
public class UncommittedLoadFollowsRenamedStageTest {

    @TempDir
    Path dir;

    private ConcurrentDatabaseEngine engine;
    private SessionContext loader;
    private SessionContext other;

    /** An engine keeping its stages, and its write-ahead log, under the test's directory. */
    private EngineConfig config() throws IOException {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, Files.createDirectories(dir.resolve("stages"))
            .toString());
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return cfg;
    }

    @BeforeEach
    public void setUp() throws IOException {
        engine = new ConcurrentDatabaseEngine(config());
        loader = engine.createSession();
        other = engine.createSession();
        final Path file = Files.createDirectories(dir.resolve("local")).resolve("u1.csv");
        Files.write(file, "1,a\n".getBytes(StandardCharsets.UTF_8));
        for (final String sql : new String[] {"CREATE DATABASE ul", "CREATE SCHEMA ul.s", "USE SCHEMA ul.s",
            "CREATE TABLE t (a INT, b VARCHAR)", "CREATE STAGE st",
            "PUT 'file://" + file + "' @st AUTO_COMPRESS = FALSE"}) {
            say(loader, sql);
        }
        say(other, "USE SCHEMA ul.s");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    /** A statement's answer: the first column of its rows, or the second where it has one, as "a ;; b". */
    private String say(final SessionContext session, final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql, session).getRows()) {
            out.append(out.length() == 0 ? "" : " ;; ").append(row.getValue(row.getValues().size() > 1 ? 1 : 0));
        }
        return out.toString();
    }

    /** What a COPY of the stage's files into a table answers: each file's status, or that it read none. */
    private String copy(final SessionContext session, final String table, final String stage) {
        return say(session, "COPY INTO " + table + " FROM @" + stage + " FILE_FORMAT = (TYPE = CSV)");
    }

    @Test
    public void aCommittedLoadSkipsItsFilesUnderTheStagesNewName() {
        say(loader, "BEGIN");
        assertEquals("LOADED", copy(loader, "ul.s.t", "ul.s.st"));
        say(other, "ALTER STAGE st RENAME TO st2");
        // The transaction's own next COPY finds the file loaded.
        assertEquals("Copy executed with 0 files processed.", copy(loader, "ul.s.t", "ul.s.st2"));
        say(loader, "COMMIT");
        assertEquals("Copy executed with 0 files processed.", copy(loader, "ul.s.t", "ul.s.st2"));
        assertEquals("Copy executed with 0 files processed.", copy(other, "ul.s.t", "ul.s.st2"));
        assertEquals("1", say(other, "SELECT COUNT(*) FROM t"));
    }

    @Test
    public void theLoadStaysLoadedAfterARestart() throws IOException {
        say(loader, "BEGIN");
        assertEquals("LOADED", copy(loader, "ul.s.t", "ul.s.st"));
        say(other, "ALTER STAGE st RENAME TO st2");
        say(loader, "COMMIT");
        engine.shutdown();
        engine = new ConcurrentDatabaseEngine(config());
        final SessionContext restarted = engine.createSession();
        assertEquals("1", say(restarted, "SELECT COUNT(*) FROM ul.s.t"));
        assertEquals("Copy executed with 0 files processed.", copy(restarted, "ul.s.t", "ul.s.st2"));
        assertEquals("1", say(restarted, "SELECT COUNT(*) FROM ul.s.t"));
    }

    @Test
    public void aRolledBackLoadIsLoadedAgainUnderTheStagesNewName() {
        say(loader, "BEGIN");
        assertEquals("LOADED", copy(loader, "ul.s.t", "ul.s.st"));
        say(other, "ALTER STAGE st RENAME TO st2");
        say(loader, "ROLLBACK");
        assertEquals("LOADED", copy(other, "ul.s.t", "ul.s.st2"));
        assertEquals("1", say(other, "SELECT COUNT(*) FROM t"));
    }

    @Test
    public void aRenamedSchemaCarriesTheUncommittedLoad() {
        say(other, "CREATE TABLE ul.public.t2 (a INT, b VARCHAR)");
        say(loader, "BEGIN");
        assertEquals("LOADED",
            copy(loader, "ul.public.t2", "ul.s.st"));
        say(other, "USE SCHEMA ul.public");
        say(other, "ALTER SCHEMA ul.s RENAME TO s2");
        say(loader, "COMMIT");
        assertEquals("Copy executed with 0 files processed.",
            copy(other, "ul.public.t2", "ul.s2.st"));
        assertEquals("1", say(other, "SELECT COUNT(*) FROM ul.public.t2"));
    }
}
