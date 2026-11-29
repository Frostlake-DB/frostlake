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

package dev.frostlake.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * An engine under {@code host.lockdown} refuses what would let a statement act as the server's operating-system
 * user: a Java, Scala or Python handler is neither created nor run, a PUT reads no file of the host and a GET
 * writes none, and a stage takes no local URL whatever {@code stage.file.urlEnabled} says. SQL routines work as
 * before, and an engine not locked down does all of it.
 */
public class HostLockdownTest {

    /** A Java function whose handler writes the file its argument names. */
    private static final String WRITER = """
        CREATE OR REPLACE FUNCTION LOCK_DB.PUBLIC.WRITE_IT(P VARCHAR) RETURNS VARCHAR LANGUAGE JAVA
        HANDLER = 'W.w' AS $$
        public class W {
            public static String w(String p) throws Exception {
                java.nio.file.Files.write(java.nio.file.Paths.get(p), new byte[] {1});
                return "written";
            }
        }
        $$""";

    @TempDir
    private Path work;

    private EngineConfig config;
    private DatabaseEngine engine;

    @BeforeEach
    public void startEngine() {
        config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, work.resolve("stages").toString());
        engine = new DatabaseEngine(config);
        run("CREATE DATABASE LOCK_DB");
        run("USE SCHEMA LOCK_DB.PUBLIC");
        run("CREATE STAGE LOCK_DB.PUBLIC.FILES");
    }

    @AfterEach
    public void stopEngine() {
        engine.shutdown();
    }

    private void lockDown() {
        config.setProperty(EngineConfig.PROP_HOST_LOCKDOWN, "true");
    }

    private void run(final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private String refusal(final String sql) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        });
        return refused.getMessage();
    }

    private static void assertHandlerRefused(final String language, final String message) {
        assertTrue(message.contains("LANGUAGE " + language + " handlers are refused on this server: host.lockdown"
            + " is on"), message);
    }

    @Test
    public void aHostReachingHandlerIsNotCreated() {
        lockDown();
        assertHandlerRefused("JAVA", refusal(WRITER));
        assertHandlerRefused("PYTHON", refusal("CREATE FUNCTION LOCK_DB.PUBLIC.PF() RETURNS INT LANGUAGE PYTHON"
            + " RUNTIME_VERSION = '3.11' HANDLER = 'f' AS $$\ndef f():\n    return 1\n$$"));
        assertHandlerRefused("SCALA", refusal("CREATE FUNCTION LOCK_DB.PUBLIC.SF() RETURNS INT LANGUAGE SCALA"
            + " RUNTIME_VERSION = '2.12' HANDLER = 'S.f' AS $$\nobject S { def f(): Int = 1 }\n$$"));
        assertHandlerRefused("JAVA", refusal("CREATE PROCEDURE LOCK_DB.PUBLIC.JP() RETURNS VARCHAR LANGUAGE JAVA"
            + " RUNTIME_VERSION = '17' PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'P.p' AS $$\n"
            + "public class P { public String p(com.snowflake.snowpark_java.Session s) { return \"x\"; } }\n$$"));
        assertHandlerRefused("PYTHON", refusal("WITH AP AS PROCEDURE () RETURNS INT LANGUAGE PYTHON"
            + " RUNTIME_VERSION = '3.11' PACKAGES = ('snowflake-snowpark-python') HANDLER = 'f' AS $$\n"
            + "def f(session):\n    return 1\n$$ CALL AP()"));
    }

    @Test
    public void aHandlerTheCatalogHoldsIsNotRun() {
        final Path target = work.resolve("made-by-handler");
        run(WRITER);
        lockDown();
        assertHandlerRefused("JAVA", refusal("SELECT LOCK_DB.PUBLIC.WRITE_IT('" + target + "')"));
        assertFalse(Files.exists(target), "the handler wrote nothing");
    }

    @Test
    public void aSqlRoutineStillRuns() {
        lockDown();
        run("CREATE FUNCTION LOCK_DB.PUBLIC.TWICE(A INT) RETURNS INT AS 'A * 2'");
        final ExecutionResult result = engine.execute("SELECT LOCK_DB.PUBLIC.TWICE(21)");
        assertTrue(result.isSuccess(), result.getErrorMessage());
        assertEquals("42", String.valueOf(result.getResultSets().get(0).getRows().get(0).getValue(0)));
    }

    @Test
    public void putReadsNoFileOfTheHost() throws IOException {
        final Path source = work.resolve("secret.txt");
        Files.write(source, "secret".getBytes(StandardCharsets.UTF_8));
        lockDown();
        final String message = refusal("PUT 'file://" + source + "' @LOCK_DB.PUBLIC.FILES");
        assertEquals("PUT is refused on this server: host.lockdown is on, and PUT reads and writes the server's"
            + " own file system.", message);
        final ExecutionResult listed = engine.execute("LIST @LOCK_DB.PUBLIC.FILES");
        assertTrue(listed.isSuccess(), listed.getErrorMessage());
        assertEquals(0, listed.getResultSets().get(0).getRows().size());
    }

    @Test
    public void getWritesNoFileOfTheHost() throws IOException {
        final Path source = work.resolve("staged.txt");
        Files.write(source, "staged".getBytes(StandardCharsets.UTF_8));
        run("PUT 'file://" + source + "' @LOCK_DB.PUBLIC.FILES AUTO_COMPRESS = FALSE");
        final Path target = work.resolve("made").resolve("by").resolve("get");
        lockDown();
        final String message = refusal("GET @LOCK_DB.PUBLIC.FILES 'file://" + target + "/'");
        assertEquals("GET is refused on this server: host.lockdown is on, and GET reads and writes the server's"
            + " own file system.", message);
        assertFalse(Files.exists(work.resolve("made")), "no directory was made");
    }

    @Test
    public void aStageTakesNoLocalUrl() {
        config.setProperty(EngineConfig.PROP_STAGE_FILE_URL_ENABLED, "true");
        run("CREATE STAGE LOCK_DB.PUBLIC.LOCAL_BEFORE URL = 'file://" + work + "'");
        lockDown();
        refusal("CREATE STAGE LOCK_DB.PUBLIC.LOCAL_AFTER URL = 'file://" + work + "'");
    }

    @Test
    public void anEngineNotLockedDownDoesAllOfIt() throws IOException {
        final Path target = work.resolve("made-by-handler");
        run(WRITER);
        final ExecutionResult result = engine.execute("SELECT LOCK_DB.PUBLIC.WRITE_IT('" + target + "')");
        assertTrue(result.isSuccess(), result.getErrorMessage());
        assertTrue(Files.exists(target), "the handler wrote its file");
        final Path source = work.resolve("open.txt");
        Files.write(source, "open".getBytes(StandardCharsets.UTF_8));
        run("PUT 'file://" + source + "' @LOCK_DB.PUBLIC.FILES");
        run("GET @LOCK_DB.PUBLIC.FILES 'file://" + work.resolve("fetched") + "/'");
        assertTrue(Files.exists(work.resolve("fetched").resolve("open.txt.gz")), "the file was fetched");
    }
}
