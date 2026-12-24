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
import org.junit.jupiter.api.Test;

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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The standalone server ends its process when its listener ends of an Error, where it used to stay up with its port
 * open and every request waiting: the process ends with status 3, the reason logged, so whatever started it sees it
 * gone. The exit is the orderly one - the server is stopped by its shutdown hook - and a process whose shutdown cannot
 * end is halted with the same status. Each case runs a server in a JVM of its own, since the server under test ends
 * the JVM it runs in. Engine only.
 */
public class ServerProcessExitTest {

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /**
     * Runs {@link FailingServerProcess}, sends it the one request its listener ends at, and waits for it to end. The
     * server takes its port itself and the process says which: only that server can answer there while the process
     * lives, so the request cannot reach a server of another test that happens to run beside this one.
     */
    private int exitStatus(final String run, final Path dir) throws IOException, InterruptedException {
        final Process process = new ProcessBuilder(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java", "-Xmx512m",
            "-Duser.home=" + dir, "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
            FailingServerProcess.class.getName(), run)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .redirectOutput(dir.resolve("output.txt").toFile())
            .start();
        try {
            final int port = portOf(process, dir);
            assertTrue(healthy(port), "the server did not answer: " + printed(dir));
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                fail("the process is still up: " + printed(dir) + "\nits threads:\n" + threads(process, dir));
            }
            // The process is gone, and its port with it; that a server closes its ports itself when its listener
            // ends, in a process that goes on, is ListenerFailureTest's to show.
            return process.exitValue();
        } finally {
            process.destroyForcibly();
        }
    }

    /** The port the process's server took, once the process has written it: its server listens from then on. */
    private static int portOf(final Process process, final Path dir) throws IOException, InterruptedException {
        final Path told = dir.resolve(FailingServerProcess.PORT_FILE);
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (!Files.exists(told)) {
            if (System.nanoTime() >= until) {
                fail("the server never started: " + printed(dir) + "\nits threads:\n" + threads(process, dir));
            }
            // Waits for the port or for the end of the process, whichever comes first.
            if (process.waitFor(20, TimeUnit.MILLISECONDS)) {
                assertTrue(Files.exists(told), "the server ended before it served: " + printed(dir));
            }
        }
        return Integer.parseInt(Files.readString(told, StandardCharsets.UTF_8));
    }

    /** Whether the health check answers 200. */
    private boolean healthy(final int port) throws InterruptedException {
        try {
            return client.send(HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + port + "/api/health"))
                .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString())
                .statusCode() == 200;
        } catch (final IOException notServing) {
            return false;
        }
    }

    /** The threads of a process that should have ended and has not, as the JDK's own tool lists them. */
    private static String threads(final Process process, final Path dir) throws IOException, InterruptedException {
        final Path listed = dir.resolve("threads.txt");
        final ProcessBuilder tool = new ProcessBuilder(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "jcmd",
            String.valueOf(process.pid()), "Thread.print")
            .redirectErrorStream(true)
            .redirectOutput(listed.toFile());
        // The tool is a JVM too, and needs none of the options the tests' JVMs are started with.
        tool.environment().remove("JAVA_TOOL_OPTIONS");
        try {
            final Process listing = tool.start();
            if (!listing.waitFor(60, TimeUnit.SECONDS)) {
                listing.destroyForcibly().waitFor();
            }
        } catch (final IOException noTool) {
            return "not listed: " + noTool.getMessage();
        }
        return Files.exists(listed) ? Files.readString(listed, StandardCharsets.UTF_8) : "";
    }

    /** What the process wrote: its output, and its log, which the test configuration keeps in a file. */
    private static String printed(final Path dir) throws IOException {
        final StringBuilder all = new StringBuilder();
        for (final String name : new String[] {"output.txt", "db-engine-test.log"}) {
            if (Files.exists(dir.resolve(name))) {
                all.append(Files.readString(dir.resolve(name), StandardCharsets.UTF_8));
            }
        }
        return all.toString();
    }

    private static void delete(final Path dir) {
        final File[] files = dir.toFile().listFiles();
        if (files != null) {
            for (final File file : files) {
                if (file.isDirectory()) {
                    delete(file.toPath());
                } else {
                    assertTrue(file.delete(), file.toString());
                }
            }
        }
        assertTrue(dir.toFile().delete(), dir.toString());
    }

    @Test
    public void theStandaloneServerEndsItsProcessWithStatusThreeAndTheReason() throws Exception {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final Path dir = Files.createTempDirectory("fl-server-exit");
        try {
            assertEquals(ExitOnServerFailure.STATUS, exitStatus("main", dir), printed(dir));
            assertEquals(3, ExitOnServerFailure.STATUS);
            final String printed = printed(dir);
            assertTrue(printed.contains("Exception in thread \"HTTP-Dispatcher\" java.lang.OutOfMemoryError: Java heap"
                + " space"), printed);
            assertTrue(printed.contains("ended: the server can accept no request any more and closes its ports"),
                printed);
            assertTrue(printed.contains("can no longer serve (java.lang.OutOfMemoryError: Java heap space): the process"
                + " ends with status 3"), printed);
            // The exit is the orderly one: the shutdown hook stopped the server.
            assertTrue(printed.indexOf("Frostlake HTTP server stopped") > printed.indexOf("the process ends with"),
                printed);
        } finally {
            delete(dir);
        }
    }

    @Test
    public void aProcessWhoseShutdownCannotEndIsHaltedWithTheSameStatus() throws Exception {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final Path dir = Files.createTempDirectory("fl-server-halt");
        try {
            assertEquals(ExitOnServerFailure.STATUS, exitStatus("hang", dir), printed(dir));
            assertTrue(printed(dir).contains("the process ends with status 3"), printed(dir));
        } finally {
            delete(dir);
        }
    }
}
