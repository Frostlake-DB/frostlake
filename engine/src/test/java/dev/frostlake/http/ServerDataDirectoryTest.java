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

import dev.frostlake.LiveSnowflake;
import dev.frostlake.jdbc.DatabaseDriver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The standalone server on a data directory, each run a process of its own: it is stopped, killed and started again
 * and its data is there, in either locking mode; what it says as it starts; and what it refuses, with exit status 1
 * and one line of explanation. Engine only.
 */
public class ServerDataDirectoryTest {

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<Process> started = new ArrayList<Process>();
    private Path data;
    private int runs;

    @BeforeEach
    public void setUp() {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        data = dir.resolve("data");
    }

    @AfterEach
    public void tearDown() throws InterruptedException {
        for (final Process process : started) {
            process.destroyForcibly().waitFor();
        }
    }

    /** Starts a server in a working directory of its own, where it leaves its port, its output and its log. */
    private Path launch(final String... arguments) throws IOException {
        final Path run = Files.createDirectory(dir.resolve("run" + ++runs));
        final List<String> command = new ArrayList<String>(Arrays.asList(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java", "-Xmx512m",
            "-Duser.home=" + run, "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
            DataServerProcess.class.getName()));
        command.addAll(Arrays.asList(arguments));
        final ProcessBuilder builder = new ProcessBuilder(command).directory(run.toFile())
            .redirectOutput(run.resolve("out.txt").toFile()).redirectError(run.resolve("err.txt").toFile());
        builder.environment().remove("SQL_ENGINE_DATA_DIR");
        started.add(builder.start());
        return run;
    }

    private Process last() {
        return started.get(started.size() - 1);
    }

    private int port(final Path run) throws IOException, InterruptedException {
        final Path told = run.resolve(FailingServerProcess.PORT_FILE);
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (!Files.exists(told)) {
            if (System.nanoTime() >= until || last().waitFor(20, TimeUnit.MILLISECONDS) && !Files.exists(told)) {
                fail("the server did not start: " + printed(run, "out.txt") + printed(run, "err.txt"));
            }
        }
        return Integer.parseInt(Files.readString(told, StandardCharsets.UTF_8));
    }

    private static String printed(final Path run, final String file) throws IOException {
        return Files.readString(run.resolve(file), StandardCharsets.UTF_8);
    }

    /** The answer's body, which holds the statement's rows. */
    private String sql(final int port, final String statement) throws IOException, InterruptedException {
        final String body = client.send(HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/api/execute")).timeout(Duration.ofSeconds(60))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"sql\": \"" + statement + "\"}")).build(),
            HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(body.contains("\"success\":true"), body);
        return body;
    }

    private void assertRows(final int port, final String rows) throws IOException, InterruptedException {
        final String answered = sql(port, "SELECT i FROM d.public.t ORDER BY i");
        assertTrue(answered.contains("\"rows\":" + rows), answered);
    }

    private static void ended(final Process process, final int status) throws InterruptedException {
        assertTrue(process.waitFor(120, TimeUnit.SECONDS), "the process ends");
        assertEquals(status, process.exitValue());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theDataOutlivesAStopAndAKill(final boolean parallelWrites) throws Exception {
        final Path file = Files.writeString(dir.resolve("server.properties"),
            "concurrency.parallelWrites=" + parallelWrites + "\n");
        final String[] arguments = {"0", file.toString(), "--data", data.toString()};
        final Path first = launch(arguments);
        int port = port(first);
        assertTrue(printed(first, "out.txt").contains("Data directory " + data
            + ": nothing to restore yet; what is committed from now on is kept there"), printed(first, "out.txt"));
        sql(port, "CREATE DATABASE d");
        sql(port, "CREATE TABLE d.public.t (i INT)");
        sql(port, "CREATE TEMPORARY TABLE d.public.gone (i INT)");
        sql(port, "INSERT INTO d.public.t VALUES (1)");
        // SIGTERM: the stop is the orderly one and writes a checkpoint.
        last().destroy();
        ended(last(), 143);
        assertTrue(Files.exists(data.resolve("wal-checkpoints").resolve("cp-1").resolve("state")));
        assertEquals("", Files.readString(data.resolve("frostlake.lock")));

        final Path second = launch(arguments);
        port = port(second);
        assertTrue(printed(second, "out.txt").matches("(?s).*Data directory " + data + ": restored 1 table with 1 row in"
            + " \\d+\\.\\d s, from checkpoint cp-1 and 0 log records.*"), printed(second, "out.txt"));
        assertRows(port, "[[1]]");
        sql(port, "INSERT INTO d.public.t VALUES (2)");
        // SIGKILL: nothing of the server's runs any more.
        last().destroyForcibly();
        ended(last(), 137);

        final Path third = launch(arguments);
        port = port(third);
        assertTrue(printed(third, "out.txt").matches("(?s).*Data directory " + data + ": restored 1 table with 2 rows in"
            + " \\d+\\.\\d s, from checkpoint cp-1 and 1 log record\\R.*"), printed(third, "out.txt"));
        assertRows(port, "[[1],[2]]");
        assertFalse(printed(third, "err.txt").contains("Warning"), printed(third, "err.txt"));
    }

    @Test
    public void theServerAndTheEmbeddedUrlPassADirectoryToEachOther() throws Exception {
        final String url = "jdbc:frostlake:file:" + data;
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE d");
            statement.execute("CREATE TABLE d.public.t (i INT)");
            statement.execute("INSERT INTO d.public.t VALUES (1)");
            final Path refused = launch("0", "--data", data.toString());
            ended(last(), 1);
            assertTrue(printed(refused, "err.txt").contains("Error: Data directory " + data + " is open in another"
                + " Frostlake process (process " + ProcessHandle.current().pid() + "). A directory takes one process at a"
                + " time: end the other one, or name a different directory." + System.lineSeparator()),
                printed(refused, "err.txt"));
            assertFalse(printed(refused, "err.txt").contains("\tat "), "no stack trace");
        } finally {
            DatabaseDriver.closeFileEngine(data.toString());
        }
        final int port = port(launch("0", "--data=" + data));
        assertRows(port, "[[1]]");
        sql(port, "INSERT INTO d.public.t VALUES (2)");
        last().destroy();
        ended(last(), 143);
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM d.public.t")) {
            assertTrue(rows.next());
            assertEquals(2, rows.getInt(1));
        } finally {
            DatabaseDriver.closeFileEngine(data.toString());
        }
    }

    @Test
    public void whatTheServerRefusesItSaysInOneLine() throws Exception {
        Files.createDirectory(data);
        Files.writeString(data.resolve("beach.jpg"), "x");
        final Path foreign = launch("0", "--data", data.toString());
        ended(last(), 1);
        assertTrue(printed(foreign, "err.txt").contains("Error: The directory " + data + " holds beach.jpg and no"
            + " Frostlake data: nothing was written into it. Name an empty directory, one that does not exist yet, or one"
            + " a Frostlake engine wrote."), printed(foreign, "err.txt"));
        assertFalse(printed(foreign, "err.txt").contains("\tat "), "no stack trace");
        final Path file = Files.writeString(dir.resolve("snapshots.properties"), "persistence.enabled=true\n");
        final Path contradicted = launch("0", file.toString(), "--data", data.toString());
        ended(last(), 1);
        assertTrue(printed(contradicted, "err.txt").contains("Error: --data " + data + " and persistence.enabled=true"
            + " contradict each other: a data directory is kept by a write-ahead log, not by periodic snapshots. Remove"
            + " one of them."), printed(contradicted, "err.txt"));
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("localhost"))) {
            final Path busy = launch(String.valueOf(taken.getLocalPort()), "--data", dir.resolve("other").toString());
            ended(last(), 1);
            assertTrue(printed(busy, "err.txt").contains("Error: the server did not start: "), printed(busy, "err.txt"));
            assertEquals("", Files.readString(dir.resolve("other").resolve("frostlake.lock")), "the directory is let go");
        }
    }
}
