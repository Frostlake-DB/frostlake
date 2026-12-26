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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Two accounts, each a server in a process and on a data directory of its own: a database of one is replicated to
 * the other over HTTP, stays readable there when its primary's process is killed, is there after its own process is
 * killed and started again, and is refreshed again once the primary is back. Engine only.
 */
public class ReplicationBetweenProcessesTest {

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<Process> started = new ArrayList<Process>();
    private int runs;

    @BeforeEach
    public void setUp() {
        assumeFalse(LiveSnowflake.enabled(), "the servers under test are the local ones");
    }

    @AfterEach
    public void tearDown() throws InterruptedException {
        for (final Process process : started) {
            process.destroyForcibly().waitFor();
        }
    }

    /** Starts an account's server and answers its port. */
    private int start(final String account, final boolean parallelWrites, final String more)
            throws IOException, InterruptedException {
        final Path run = Files.createDirectory(dir.resolve("run" + ++runs));
        final Path settings = Files.writeString(run.resolve("server.properties"), "organization.name=MYORG\n"
            + "account.name=" + account + "\naccount.id=LOC" + account + "\nconcurrency.parallelWrites="
            + parallelWrites + "\n" + more);
        final ProcessBuilder builder = new ProcessBuilder(Arrays.asList(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java", "-Xmx512m",
            "-Duser.home=" + run, "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
            DataServerProcess.class.getName(), "0", settings.toString(), "--data", dir.resolve(account).toString()))
            .directory(run.toFile()).redirectOutput(run.resolve("out.txt").toFile())
            .redirectError(run.resolve("err.txt").toFile());
        builder.environment().remove("SQL_ENGINE_DATA_DIR");
        final Process process = builder.start();
        started.add(process);
        final Path told = run.resolve(FailingServerProcess.PORT_FILE);
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (!Files.exists(told)) {
            if (System.nanoTime() >= until || process.waitFor(20, TimeUnit.MILLISECONDS) && !Files.exists(told)) {
                fail("the server did not start: " + Files.readString(run.resolve("out.txt"))
                    + Files.readString(run.resolve("err.txt")));
            }
        }
        return Integer.parseInt(Files.readString(told, StandardCharsets.UTF_8));
    }

    private Process last() {
        return started.get(started.size() - 1);
    }

    private String answer(final int port, final String statement) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + port + "/api/execute"))
            .timeout(Duration.ofSeconds(60)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"sql\": \"" + statement + "\"}")).build(),
            HttpResponse.BodyHandlers.ofString()).body();
    }

    private void run(final int port, final String... statements) throws IOException, InterruptedException {
        for (final String statement : statements) {
            final String answered = answer(port, statement);
            assertTrue(answered.contains("\"success\":true"), statement + " -> " + answered);
        }
    }

    private void assertRows(final int port, final String rows) throws IOException, InterruptedException {
        final String answered = answer(port, "SELECT i, v FROM sales.public.t ORDER BY i");
        assertTrue(answered.contains("\"rows\":" + rows), answered);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aDatabaseIsReplicatedToAnotherProcess(final boolean parallelWrites) throws Exception {
        int primary = start("ONE", parallelWrites, "");
        final Process primaryProcess = last();
        run(primary, "CREATE DATABASE sales", "CREATE TABLE sales.public.t (i INT, v VARCHAR)",
            "INSERT INTO sales.public.t VALUES (1, 'a'), (2, 'b')",
            "ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS myorg.two");
        final String peer = "replication.peer.MYORG.ONE=http://127.0.0.1:";
        int secondary = start("TWO", parallelWrites, peer + primary + "\n");
        run(secondary, "CREATE DATABASE sales AS REPLICA OF myorg.one.sales", "ALTER DATABASE sales REFRESH");
        assertRows(secondary, "[[1,\"a\"],[2,\"b\"]]");

        primaryProcess.destroyForcibly().waitFor();
        final String refused = answer(secondary, "ALTER DATABASE sales REFRESH");
        assertTrue(refused.contains("\"success\":false") && refused.contains("Account 'MYORG.ONE' could not be asked"),
            refused);
        assertRows(secondary, "[[1,\"a\"],[2,\"b\"]]");

        last().destroyForcibly().waitFor();
        primary = start("ONE", parallelWrites, "");
        run(primary, "DELETE FROM sales.public.t WHERE i = 1", "INSERT INTO sales.public.t VALUES (3, 'c')");
        secondary = start("TWO", parallelWrites, peer + primary + "\n");
        assertRows(secondary, "[[1,\"a\"],[2,\"b\"]]");
        run(secondary, "ALTER DATABASE sales REFRESH");
        assertRows(secondary, "[[2,\"b\"],[3,\"c\"]]");
    }
}
