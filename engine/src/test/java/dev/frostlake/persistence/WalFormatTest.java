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

import dev.frostlake.BuildInfo;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a write-ahead log says of its format: one a later version wrote is refused with every byte left as it was, and
 * told apart from a record a crash tore, which is cut, and from damage, which is kept in a copy first. A log a former
 * version kept in a file is moved into a directory of that name, which such a version cannot open, once a start on it has
 * succeeded.
 */
public class WalFormatTest {

    private static final int MAGIC = 0x53465731;
    private static final long NO_INSTANT = Long.MIN_VALUE;

    @TempDir
    Path dir;

    private Path data() throws IOException {
        final Path data = dir.resolve("data");
        // The stages' directory first: an engine takes files beside no log for a former run's.
        Files.createDirectories(data.resolve("stages"));
        return data;
    }

    private static DatabaseEngine start(final Path data) {
        return start(data, false);
    }

    private static DatabaseEngine start(final Path data, final boolean strict) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, data.resolve("wal.log").toString());
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_REPLAY_STRICT, String.valueOf(strict));
        return new DatabaseEngine(config);
    }

    private static String refusal(final Path data, final boolean strict) {
        return assertThrows(IllegalStateException.class, new Executable() {
            @Override
            public void execute() {
                start(data, strict).shutdown();
            }
        }).getMessage();
    }

    private static String values(final DatabaseEngine engine) {
        final StringBuilder all = new StringBuilder();
        for (final Row row : engine.executeQuery("SELECT i FROM d.PUBLIC.t ORDER BY i").getRows()) {
            all.append(all.length() > 0 ? "," : "").append(row.getValue(0));
        }
        return all.toString();
    }

    /** Runs an engine that commits 1, 2 and 3 and ends; answers the log's file. */
    private static Path fill(final Path data) {
        final DatabaseEngine engine = start(data);
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
        for (int i = 1; i <= 3; i++) {
            engine.execute("INSERT INTO d.PUBLIC.t VALUES (" + i + ")");
        }
        engine.shutdown();
        return WriteAheadLog.fileOf(data.resolve("wal.log"));
    }

    private static byte[] frame(final int kind, final byte[] body) throws IOException {
        final CRC32 crc = new CRC32();
        crc.update(kind);
        crc.update(body, 0, body.length);
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(1);
        out.writeByte(kind);
        out.writeInt(body.length);
        out.writeInt((int) crc.getValue());
        out.write(body);
        return bytes.toByteArray();
    }

    @Test
    public void aLaterFormatIsRefusedAndNothingChanged() throws IOException {
        final Path data = data();
        final Path log = fill(data);
        final ByteArrayOutputStream later = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(later);
        out.writeInt(MAGIC);
        out.writeByte(12);
        out.writeLong(0L);
        out.writeUTF("9.1.0");
        out.write("what only that version reads".getBytes(StandardCharsets.UTF_8));
        Files.write(log, later.toByteArray());
        final Map<String, String> before = DirectoryCopies.contents(data);
        final String named = data.resolve("wal.log").toString();
        final String expected = "Cannot open the write-ahead log at " + named + ": " + named + " has format 12, written by"
            + " Frostlake 9.1.0; this is Frostlake " + BuildInfo.version() + ", which reads formats up to 11. Start it"
            + " with the version that wrote it or a later one. Nothing was changed.";
        assertEquals(expected, refusal(data, false));
        assertEquals(expected, refusal(data, true));
        assertEquals(before, DirectoryCopies.contents(data));
    }

    @Test
    public void aWholeRecordOfAnUnknownKindIsRefusedAndNothingChanged() throws IOException {
        final Path data = data();
        final Path log = fill(data);
        final long whole = Files.size(log);
        Files.write(log, frame(77, new byte[] {1, 2, 3}), StandardOpenOption.APPEND);
        final Map<String, String> before = DirectoryCopies.contents(data);
        final String expected = "Cannot open the write-ahead log: " + data.resolve("wal.log") + " holds a record at byte "
            + whole + " that this version, Frostlake " + BuildInfo.version() + ", does not know (kind 77); the log was"
            + " begun by Frostlake " + BuildInfo.version() + ". Start it with the latest version it was used with, or a"
            + " later one. Nothing was changed.";
        assertEquals(expected, refusal(data, false));
        assertEquals(expected, refusal(data, true));
        assertEquals(before, DirectoryCopies.contents(data));
    }

    /** A record of a known kind that holds more than this version reads is a later version's too. */
    @Test
    public void aWholeRecordOfAnotherLayoutIsRefused() throws IOException {
        final Path data = data();
        final Path log = fill(data);
        Files.write(log, frame(3, new byte[] {0, 0, 0, 0, 9}), StandardOpenOption.APPEND);
        final Map<String, String> before = DirectoryCopies.contents(data);
        assertTrue(refusal(data, false).contains("does not know (kind 3)"));
        assertEquals(before, DirectoryCopies.contents(data));
    }

    @Test
    public void aRecordTornAnywhereIsCut() throws IOException {
        final Path data = data();
        final Path log = fill(data);
        final byte[] all = Files.readAllBytes(log);
        final long last = lastRecord(all);
        for (int end = (int) last; end < all.length; end++) {
            Files.write(log, Arrays.copyOf(all, end));
            final WriteAheadLog torn = new WriteAheadLog(data.resolve("wal.log"));
            assertEquals(4, torn.readAll().size(), "torn at " + end);
            torn.close();
            assertEquals(last, Files.size(log), "torn at " + end);
        }
        // The file grew before the record's bytes were written.
        final byte[] grown = all.clone();
        Arrays.fill(grown, (int) last + 20, grown.length, (byte) 0);
        Files.write(log, grown);
        final DatabaseEngine engine = start(data, true);
        assertEquals("1,2", values(engine));
        engine.shutdown();
        assertFalse(Files.exists(data.resolve("wal.log.damaged")));
    }

    /** Where the last record of a log begins. */
    private static long lastRecord(final byte[] log) {
        int at = 15 + log[14];
        while (true) {
            final int length = (log[at + 2] & 0xFF) << 24 | (log[at + 3] & 0xFF) << 16 | (log[at + 4] & 0xFF) << 8
                | log[at + 5] & 0xFF;
            if (at + 10 + length == log.length) {
                return at;
            }
            at += 10 + length;
        }
    }

    @Test
    public void aDamagedRecordBeforeTheLastIsKeptInACopy() throws IOException {
        final Path data = data();
        final Path log = fill(data);
        final byte[] all = Files.readAllBytes(log);
        final byte[] damaged = all.clone();
        // Inside the first record, which creates the database.
        damaged[40] ^= 0x10;
        Files.write(log, damaged);
        final WriteAheadLog read = new WriteAheadLog(data.resolve("wal.log"));
        assertEquals(0, read.readAll().size());
        assertEquals(1, read.takeSetAside().size());
        read.close();
        assertTrue(Arrays.equals(damaged, Files.readAllBytes(data.resolve("wal.log.damaged"))));
    }

    /** A log of format 3, as a former version kept it in a file. */
    private static void writeFormer(final Path log, final String... statements) throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(MAGIC);
        out.writeByte(3);
        for (final String statement : statements) {
            final byte[] text = statement.getBytes(StandardCharsets.UTF_8);
            out.writeByte(1);
            out.writeInt(1);
            out.writeLong(NO_INSTANT);
            out.writeInt(text.length);
            out.write(text);
        }
        Files.write(log, bytes.toByteArray());
    }

    @Test
    public void aFormerVersionsLogMovesIntoADirectoryOnceTheStartSucceeds() throws IOException {
        final Path data = data();
        final Path log = data.resolve("wal.log");
        writeFormer(log, "CREATE DATABASE d", "CREATE TABLE d.PUBLIC.t (i INT)", "INSERT INTO d.PUBLIC.t VALUES (1)",
            "INSERT INTO d.PUBLIC.gone VALUES (1)");
        final byte[] former = Files.readAllBytes(log);
        assertTrue(refusal(data, true).startsWith("Write-ahead log recovery could not re-apply 1 logged transaction(s)"));
        assertTrue(Arrays.equals(former, Files.readAllBytes(log)), "a refused start leaves it to the former version");
        writeFormer(log, "CREATE DATABASE d", "CREATE TABLE d.PUBLIC.t (i INT)", "INSERT INTO d.PUBLIC.t VALUES (1)");
        final DatabaseEngine engine = start(data, true);
        assertTrue(Files.isDirectory(log));
        assertTrue(Files.isRegularFile(log.resolve("log")));
        assertFalse(Files.exists(data.resolve("wal.log.former")));
        assertFalse(Files.exists(data.resolve("wal.log.new")));
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
        engine.shutdown();
        final DatabaseEngine again = start(data, true);
        assertEquals("1,2", values(again));
        again.shutdown();
    }

    /** The move is two renames: a crash before the first, between them or after them loses nothing. */
    @Test
    public void aCrashDuringTheMoveLosesNothing() throws IOException {
        final Path data = data();
        final Path log = data.resolve("wal.log");
        writeFormer(log, "CREATE DATABASE d", "CREATE TABLE d.PUBLIC.t (i INT)", "INSERT INTO d.PUBLIC.t VALUES (1)");
        final byte[] former = Files.readAllBytes(log);
        start(data).shutdown();
        final byte[] moved = Files.readAllBytes(log.resolve("log"));

        // Between the renames: the former log is aside, the new one is whole and not in its place.
        final Path between = Files.createDirectories(dir.resolve("between/stages")).getParent();
        Files.write(between.resolve("wal.log.former"), former);
        Files.write(Files.createDirectory(between.resolve("wal.log.new")).resolve("log"), moved);
        requireMoved(between);

        // Before the first: the new one is only begun.
        final Path begun = Files.createDirectories(dir.resolve("begun/stages")).getParent();
        Files.write(begun.resolve("wal.log"), former);
        Files.write(Files.createDirectory(begun.resolve("wal.log.new")).resolve("log"), Arrays.copyOf(moved, 30));
        requireMoved(begun);

        // After both: the former one still lies aside.
        final Path after = Files.createDirectories(dir.resolve("after/stages")).getParent();
        Files.write(Files.createDirectory(after.resolve("wal.log")).resolve("log"), moved);
        Files.write(after.resolve("wal.log.former"), former);
        requireMoved(after);
    }

    private static void requireMoved(final Path data) {
        final DatabaseEngine engine = start(data, true);
        assertEquals("1", values(engine));
        engine.shutdown();
        assertTrue(Files.isRegularFile(data.resolve("wal.log").resolve("log")));
        assertFalse(Files.exists(data.resolve("wal.log.former")));
        assertFalse(Files.exists(data.resolve("wal.log.new")));
    }
}
