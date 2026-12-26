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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * A clone made by {@code cloneInstance()} starts with its source engine's configuration — the stage, security,
 * limit and handler settings an embedder passed in — so a locked-down engine's clone is locked down too; but it keeps
 * its state in memory, writing nothing into the source's persistence directory, write-ahead log or stages.
 */
public class CloneKeepsConfigurationTest {

    @TempDir
    private Path work;

    @Test
    public void theCloneStartsWithTheSourceSettings() throws Exception {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, work.resolve("stages").toString());
        config.setProperty(EngineConfig.PROP_STAGE_S3_FETCH, "true");
        config.setProperty(EngineConfig.PROP_STAGE_S3_LOCAL_ROOT, work.resolve("s3").toString());
        config.setProperty(EngineConfig.PROP_STAGE_S3_ENDPOINT, "http://s3.example:9000");
        config.setProperty(EngineConfig.PROP_QUERY_MEMORY_LIMIT_MB, "512");
        config.setProperty(EngineConfig.PROP_HOST_LOCKDOWN, "true");
        config.setProperty(EngineConfig.PROP_PYTHON_VENV, work.resolve("venv").toString());
        final DatabaseEngine engine = new DatabaseEngine(config);
        final DatabaseEngine clone;
        try {
            engine.execute("CREATE DATABASE D");
            clone = engine.cloneInstance();
        } finally {
            engine.shutdown();
        }
        try {
            final EngineConfig copied = clone.getConfig();
            assertTrue(copied.isStageS3Fetch());
            assertEquals(work.resolve("s3").toString(), copied.getStageS3LocalRoot());
            assertEquals("http://s3.example:9000", copied.getStageS3Endpoint());
            assertEquals(512L, copied.getQueryMemoryLimitMb());
            assertEquals("true", copied.getProperty(EngineConfig.PROP_HOST_LOCKDOWN, "false"));
            assertEquals(work.resolve("venv").toString(), copied.getPythonVenv());
            assertEquals(1, clone.executeQuery("SHOW DATABASES LIKE 'D'").getRows().size());
            // A locked-down engine's clone runs no handler that reaches the host.
            final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    clone.execute("CREATE FUNCTION D.PUBLIC.F() RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS "
                        + "'public class H { public static int f() { return 1; } }'");
                }
            });
            assertTrue(refused.getMessage().contains("host.lockdown is on"), refused.getMessage());
        } finally {
            clone.shutdown();
        }
    }

    @Test
    public void aPersistentEngineCloneWritesNothingIntoTheSourceDirectories() throws Exception {
        final Path data = work.resolve("data");
        final Path stages = work.resolve("stages");
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, data.resolve("wal.log").toString());
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, stages.toString());
        // REMOVE is enabled on the clone because the source's configuration enables it.
        config.setProperty(EngineConfig.PROP_COMMAND_REMOVE_ENABLED, "true");
        final Path local = work.resolve("a.txt");
        Files.write(local, "hello".getBytes(StandardCharsets.UTF_8));
        final DatabaseEngine engine = new DatabaseEngine(config);
        try {
            engine.execute("CREATE DATABASE D");
            engine.execute("CREATE TABLE D.PUBLIC.T (N INT)");
            engine.execute("INSERT INTO D.PUBLIC.T VALUES (1)");
            engine.execute("CREATE STAGE D.PUBLIC.ST");
            engine.execute("PUT 'file://" + local + "' @D.PUBLIC.ST AUTO_COMPRESS = FALSE");
            final Map<String, String> before = tree(work);
            final DatabaseEngine clone = engine.cloneInstance();
            try {
                assertFalse(clone.getConfig().isPersistenceEnabled());
                assertFalse(clone.getConfig().isWalEnabled());
                clone.execute("INSERT INTO D.PUBLIC.T VALUES (2)");
                clone.execute("CREATE TABLE D.PUBLIC.ONLY_IN_CLONE (N INT)");
                clone.execute("REMOVE @D.PUBLIC.ST");
                assertEquals(0, clone.executeQuery("LIST @D.PUBLIC.ST").getRows().size());
            } finally {
                clone.shutdown();
            }
            // The clone's own stage directory comes and goes under the configured root; nothing of the source's moves.
            final Map<String, String> after = new TreeMap<>();
            for (final Map.Entry<String, String> file : tree(work).entrySet()) {
                if (before.containsKey(file.getKey())) {
                    after.put(file.getKey(), file.getValue());
                }
            }
            assertEquals(before, after);
            assertEquals(1, engine.executeQuery("LIST @D.PUBLIC.ST").getRows().size());
            assertEquals("1", String.valueOf(engine.executeQuery("SELECT COUNT(*) FROM D.PUBLIC.T").getRows().get(0)
                .getValue(0)));
        } finally {
            engine.shutdown();
        }
    }

    /** Every file under a directory, by path, with its size and modification time. */
    private static Map<String, String> tree(final Path root) throws IOException {
        final Map<String, String> files = new TreeMap<>();
        collect(root.toFile(), files);
        return files;
    }

    private static void collect(final File file, final Map<String, String> files) {
        final File[] children = file.listFiles();
        if (children == null) {
            files.put(file.getPath(), file.length() + "@" + file.lastModified());
            return;
        }
        for (final File child : children) {
            collect(child, files);
        }
    }
}
