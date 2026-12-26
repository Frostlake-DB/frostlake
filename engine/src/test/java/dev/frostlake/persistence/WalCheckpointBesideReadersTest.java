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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A checkpoint asked for by a request that shares the engine and reads without holding its data waits: another
 * session's statement could apply its changes while the snapshot is taken, and a commit logged meanwhile would count
 * as held by a snapshot that never saw it. The next statement that holds the engine still writes it as it ends. A
 * query that holds the data, as every query does where sessions do not compute beside each other, writes it at once.
 * The checkpoint is asked for from inside a function the query calls.
 */
public class WalCheckpointBesideReadersTest {

    private static ConcurrentDatabaseEngine shared;
    private static Path checkpoints;
    private static volatile String before;
    private static volatile String after;

    private Path dir;
    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the query's function does: it asks for a checkpoint and notes the snapshots kept before and after. */
    public static int poke(final int value) {
        if (before == null) {
            before = snapshots();
            shared.getEngine().checkpoint();
            after = snapshots();
        }
        return value;
    }

    private static String snapshots() {
        final List<String> names = new ArrayList<String>();
        if (Files.isDirectory(checkpoints)) {
            try (DirectoryStream<Path> kept = Files.newDirectoryStream(checkpoints)) {
                for (final Path snapshot : kept) {
                    names.add(snapshot.getFileName().toString());
                }
            } catch (final IOException unreadable) {
                throw new IllegalStateException(unreadable);
            }
        }
        Collections.sort(names);
        return names.toString();
    }

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("wal_checkpoint_beside_test_");
        checkpoints = dir.resolve("wal-checkpoints");
        before = null;
        after = null;
    }

    @AfterEach
    public void tearDown() throws IOException {
        if (engine != null) {
            engine.shutdown();
        }
        if (Files.exists(dir)) {
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                        throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(final Path left, final IOException failed)
                        throws IOException {
                    Files.deleteIfExists(left);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private void start(final boolean parallelWrites) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new ConcurrentDatabaseEngine(config);
        shared = engine;
        session = engine.createSession();
    }

    private void seed() {
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2), (3)", session);
        engine.execute("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { "
            + "public static int f(int x) { return dev.frostlake.persistence.WalCheckpointBesideReadersTest.poke(x); "
            + "} } $$", session);
    }

    private long count() {
        return ((Number) engine.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t", session).getRows().get(0).getValues()
            .get(0)).longValue();
    }

    @Test
    public void aQueryThatHoldsNoDataLeavesTheCheckpointToTheNextStatementThatDoes() {
        start(true);
        seed();

        engine.execute("SELECT poke(k) FROM t", session);

        assertEquals(before, after, "no snapshot was taken while other sessions could apply their changes");
        final String afterTheQuery = snapshots();
        assertEquals(before, afterTheQuery, "nor as the query ended");
        engine.execute("INSERT INTO t VALUES (4)", session);
        assertNotEquals(afterTheQuery, snapshots(), "the statement that held the data wrote the checkpoint owed");

        engine.execute("INSERT INTO t VALUES (5)", session);
        engine.shutdown();
        start(true);
        assertEquals(5L, count(), "the snapshot and the log after it hold every row");
    }

    @Test
    public void aCheckpointOneSessionWritesKeepsAnotherSessionsTemporaryTable() {
        start(false);
        seed();
        final SessionContext other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
        engine.execute("CREATE TEMPORARY TABLE mine (k INT)", other);
        engine.execute("INSERT INTO mine VALUES (10), (20)", other);
        engine.execute("SET add = 5", other);

        // The checkpoint is written on the thread of the first session's query.
        engine.execute("SELECT poke(k) FROM t", session);
        assertNotEquals(before, after, "the snapshot was taken");
        engine.execute("INSERT INTO t SELECT k + $add FROM mine", other);
        engine.execute("DROP TABLE mine", other);

        engine.shutdown();
        start(false);
        assertEquals(0, engine.getEngine().getWalReplayFailures().size(), "every record after the snapshot replays");
        assertEquals(5L, count(), "the rows read from the other session's temporary table are there");
    }

    @Test
    public void aQueryThatHoldsTheDataWritesTheCheckpointAtOnce() {
        start(false);
        seed();

        engine.execute("SELECT poke(k) FROM t", session);

        assertNotEquals(before, after, "the snapshot was taken where the checkpoint was asked for");
        engine.shutdown();
        start(false);
        assertEquals(3L, count());
    }
}
