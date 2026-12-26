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

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write-ahead log an earlier version of the engine wrote is read as that version wrote it: each version added
 * fields to a statement's record, and a log holds only the ones its version had. The logs here are written byte by
 * byte in each layout the engine still reads, every statement with the context its version kept, and the engine
 * starting over one holds every row of it, goes on logging behind it, and holds those rows after the next start too.
 */
public class WalFormerVersionsTest {

    private static final int MAGIC = 0x53465731;
    private static final byte TRANSACTION = 1;
    private static final long NO_INSTANT = Long.MIN_VALUE;
    /** 2026-01-01T00:00:00Z, in nanoseconds. */
    private static final long LOGGED_AT = 1_767_225_600L * 1_000_000_000L;

    @TempDir
    private Path dir;

    private EngineConfig walConfig() {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return cfg;
    }

    private static void writeString(final DataOutputStream out, final String text) throws IOException {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    /** One statement as {@code version} laid it out: its instant from 3 on, its context from 4 on, then its text. */
    private static void writeStatement(final DataOutputStream out, final int version, final String statement)
            throws IOException {
        if (version >= 3) {
            out.writeLong(version == 3 ? NO_INSTANT : LOGGED_AT);
        }
        if (version >= 4) {
            out.writeBoolean(true);
            out.writeBoolean(false);   // no session
            out.writeBoolean(false);   // no user
            out.writeBoolean(false);   // no role
            out.writeInt(0);           // no active roles
            out.writeBoolean(false);   // no database
            out.writeBoolean(false);   // no schema
            out.writeBoolean(false);   // no query ID
            out.writeInt(0);           // no counter draws
        }
        if (version >= 5) {
            out.writeInt(0);           // logged where it ran
            out.writeBoolean(false);   // no variables
            out.writeBoolean(false);   // no parameters
            out.writeInt(0);           // no results
        }
        if (version >= 6) {
            out.writeInt(0);           // no identities' answers
            out.writeBoolean(false);   // its runs are not logged apart
        }
        if (version >= 8) {
            out.writeBoolean(false);   // no DECFLOAT variables
        }
        if (version >= 9) {
            out.writeBoolean(false);   // no variable precisions
        }
        writeString(out, statement);
    }

    private void writeLog(final int version, final String[][] transactions) throws IOException {
        // The log's directory holds its stage files from the start, as one the engine itself began would.
        Files.createDirectories(dir.resolve("stages"));
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(MAGIC);
        out.writeByte(version);
        if (version >= 7) {
            out.writeLong(LOGGED_AT);
        }
        for (final String[] transaction : transactions) {
            out.writeByte(TRANSACTION);
            out.writeInt(transaction.length);
            for (final String statement : transaction) {
                writeStatement(out, version, statement);
            }
        }
        out.flush();
        Files.write(dir.resolve("wal.log"), bytes.toByteArray());
    }

    private static String rows(final DatabaseEngine engine) {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery("SELECT n, s FROM old_db.public.kept ORDER BY n").getRows()) {
            text.append(text.length() > 0 ? " | " : "").append(row.getValue(0)).append(", ").append(row.getValue(1));
        }
        return text.toString();
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 4, 5, 6, 7, 8, 9})
    public void aLogOfEachReadableVersionReplaysWhole(final int version) throws IOException {
        writeLog(version, new String[][] {
            {"CREATE DATABASE old_db"},
            {"CREATE TABLE old_db.public.kept (n INT, s VARCHAR)"},
            {"INSERT INTO old_db.public.kept VALUES (1, 'one'), (2, 'two')"},
            {"INSERT INTO old_db.public.kept VALUES (3, 'three')",
                "UPDATE old_db.public.kept SET s = 'TWO' WHERE n = 2",
                "DELETE FROM old_db.public.kept WHERE n = 1"},
            {"INSERT INTO old_db.public.kept VALUES (4, 'four')"},
        });
        final DatabaseEngine engine = new DatabaseEngine(walConfig());
        try {
            assertTrue(engine.getWalReplayFailures().isEmpty(), String.valueOf(engine.getWalReplayFailures()));
            assertEquals("2, TWO | 3, three | 4, four", rows(engine));
            engine.execute("INSERT INTO old_db.public.kept VALUES (5, 'five')");
        } finally {
            engine.shutdown();
        }
        final DatabaseEngine again = new DatabaseEngine(walConfig());
        try {
            assertTrue(again.getWalReplayFailures().isEmpty(), String.valueOf(again.getWalReplayFailures()));
            assertEquals("2, TWO | 3, three | 4, four | 5, five", rows(again));
        } finally {
            again.shutdown();
        }
    }
}
