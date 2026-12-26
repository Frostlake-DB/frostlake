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

package dev.frostlake.http;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.persistence.DataDirectory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server's command line, {@code [port] [configFile] [--data <dir>] [-f|--file <sqlFile>]}: the file named sets the
 * configuration the server AND its engine run on, and a port on the command line wins over the file's whichever
 * comes first.
 */
public class ServerArgumentsTest {

    @TempDir
    Path dir;

    private String configFile(final String... lines) throws IOException {
        final Path file = dir.resolve("server.properties");
        Files.write(file, String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
        return file.toString();
    }

    @Test
    public void thePortArgumentWinsOverTheFile() throws IOException {
        final String file = configFile("http.port=19999", "database.default=args_db");
        final EngineConfig config = ServerArguments.parse(new String[] {"22652", file}).config();
        assertEquals(22652, config.getHttpPort());
        assertEquals("args_db", config.getProperty(EngineConfig.PROP_DATABASE_DEFAULT, null));
    }

    @Test
    public void aFileWithoutAPortKeepsThePortArgument() throws IOException {
        final String file = configFile("database.default=args_db");
        assertEquals(22653, ServerArguments.parse(new String[] {"22653", file}).config().getHttpPort());
    }

    @Test
    public void aPortThatIsNoNumberLeavesTheFilesPort() throws IOException {
        final String file = configFile("http.port=19998");
        assertEquals(19998, ServerArguments.parse(new String[] {"not-a-port", file}).config().getHttpPort());
    }

    @Test
    public void theInitFileIsReadWhereverItStands() throws IOException {
        final String file = configFile("http.port=19997");
        final ServerArguments first = ServerArguments.parse(new String[] {"-f", "init.sql", "22654", file});
        assertEquals("init.sql", first.initFile());
        assertEquals(22654, first.config().getHttpPort());
        final ServerArguments last = ServerArguments.parse(new String[] {"22655", "--file", "boot.sql"});
        assertEquals("boot.sql", last.initFile());
        assertEquals(22655, last.config().getHttpPort());
        assertNull(ServerArguments.parse(new String[] {"22656"}).initFile());
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                ServerArguments.parse(new String[] {"22657", "-f"});
            }
        });
    }

    /** The engine of a server started on a file's configuration runs on it: it keeps what the file tells it to. */
    @Test
    public void theEngineRunsOnTheFilesConfiguration() throws IOException {
        final Path data = dir.resolve("data");
        final String file = configFile("persistence.enabled=true",
            "persistence.directory=" + data.toString().replace("\\", "/"), "persistence.autoSave=false");
        final DatabaseHttpServer server = new DatabaseHttpServer(ServerArguments.parse(new String[] {"0", file})
            .config());
        try {
            final SessionContext session = server.getEngine().getOrCreateSession("args");
            server.getEngine().execute("CREATE DATABASE args_keep", session);
        } finally {
            server.stop();
        }
        assertTrue(Files.exists(data.resolve("CURRENT")), "the snapshot is written where the file says");
    }

    @Test
    public void aConfigurationThatDoesNotSayStartsTheSchedulerWithTheServer() throws IOException {
        final String file = configFile("database.default=args_db");
        assertFalse(new EngineConfig(file).isTaskSchedulerAutoStart(), "an engine inside an application starts none");
        assertFalse(new EngineConfig(file).isTaskSchedulerAutoStartSet());
        final EngineConfig config = ServerArguments.parse(new String[] {"22657", file}).config();
        assertTrue(config.isTaskSchedulerAutoStart(), "the server of its own process runs what is scheduled");
    }

    @Test
    public void aConfigurationThatSaysWhetherTheSchedulerStartsIsKept() throws IOException {
        final EngineConfig off = ServerArguments.parse(new String[] {"22658", configFile("tasks.autostart=false")})
            .config();
        assertTrue(off.isTaskSchedulerAutoStartSet());
        assertFalse(off.isTaskSchedulerAutoStart());
        final EngineConfig on = ServerArguments.parse(new String[] {"22659", configFile("tasks.autostart=true")})
            .config();
        assertTrue(on.isTaskSchedulerAutoStart());
    }

    /** The message a command line is refused with. */
    private static String refusal(final String... args) {
        return assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                ServerArguments.parse(args);
            }
        }).getMessage();
    }

    /** A server that started on the defaults instead would keep nothing and tell no one. */
    @Test
    public void aNamedFileThatCannotBeReadRefusesTheStart() {
        assertEquals("configuration file cannot be read: /no/such.properties (No such file or directory)",
            refusal("0", "/no/such.properties"));
        assertEquals("configuration file cannot be read: /no/such.properties (No such file or directory)",
            refusal("0", "/no/such.properties", "--data", dir.resolve("kept").toString()));
        assertFalse(Files.exists(dir.resolve("kept")), "nothing is made for a server that does not start");
    }

    @Test
    public void theDataDirectoryIsReadWhereverItStands() throws IOException {
        final String data = dir.resolve("kept").toString();
        final String file = configFile("http.port=19996");
        final EngineConfig last = ServerArguments.parse(new String[] {"22660", file, "--data", data}).config();
        assertEquals(data, last.getDataDirectory());
        assertEquals(22660, last.getHttpPort());
        final ServerArguments first = ServerArguments.parse(new String[] {"--data=" + data, "-f", "boot.sql", "22661"});
        assertEquals(data, first.config().getDataDirectory());
        assertEquals("boot.sql", first.initFile());
        assertEquals(22661, first.config().getHttpPort());
        assertFalse(Files.exists(Path.of(data)), "reading the arguments touches no disk");
    }

    @Test
    public void withoutADataDirectoryNothingIsKept() throws IOException {
        final EngineConfig config = ServerArguments.parse(new String[] {"22662", configFile("http.port=1")}).config();
        assertNull(config.getDataDirectory());
        assertFalse(config.isWalEnabled());
        assertFalse(config.isPersistenceEnabled());
        assertEquals(0, config.getWalCheckpointInterval());
        assertFalse(config.isWalCheckpointAuto());
    }

    @Test
    public void aMalformedDataOptionIsRefused() {
        assertEquals("--data requires a directory argument", refusal("22663", "--data"));
        assertEquals("--data requires a directory argument", refusal("22663", "--data="));
        assertEquals("--data is given twice: a and b", refusal("--data", "a", "--data=b"));
        assertEquals("unknown option --dta; the arguments are [port] [configFile] [--data <dir>] [-f|--file <sqlFile>]",
            refusal("22663", "--dta", "a"));
    }

    @Test
    public void theFileMayNameTheSameDirectoryAndNoOther() throws IOException {
        final String data = dir.resolve("kept").toString();
        final String same = configFile("data.directory=" + data, "persistence.directory=" + data);
        assertEquals(data, ServerArguments.parse(new String[] {"22664", same, "--data", data}).config()
            .getDataDirectory());
        final String other = configFile("data.directory=/srv/other");
        assertEquals("--data " + data + " and data.directory=/srv/other contradict each other: they name different"
            + " directories. Remove one of them.", refusal("22664", other, "--data", data));
    }

    @Test
    public void aSettingADataDirectoryCannotHoldBesideIsRefusedWithBothNamed() throws IOException {
        final String data = dir.resolve("kept").toString();
        final String[][] cases = {
            {"persistence.enabled=true", "a data directory is kept by a write-ahead log, not by periodic snapshots"},
            {"durability.walEnabled=false", "a data directory is kept by a write-ahead log"},
            {"persistence.directory=/srv/other", "they name different directories"},
            {"durability.walFile=/srv/other/wal.log", "a data directory keeps its log in the directory, as wal.log"},
        };
        for (final String[] each : cases) {
            assertEquals("--data " + data + " and " + each[0] + " contradict each other: " + each[1]
                + ". Remove one of them.", refusal("22665", configFile(each[0]), "--data", data));
        }
    }

    @Test
    public void whatTunesADataDirectoryIsKept() throws IOException {
        final String data = dir.resolve("kept").toString();
        final String file = configFile("durability.walEnabled=true", "persistence.enabled=false",
            "durability.checkpointInterval=7", "durability.walReplayStrict=true", "tasks.autostart=false");
        final EngineConfig config = ServerArguments.parse(new String[] {"22666", file, "--data", data}).config();
        DataDirectory.configure(config);
        assertTrue(config.isWalEnabled());
        assertEquals(7, config.getWalCheckpointInterval());
        assertFalse(config.isWalCheckpointAuto());
        assertTrue(config.isWalReplayStrict());
        assertFalse(config.isTaskSchedulerAutoStart());
    }
}
