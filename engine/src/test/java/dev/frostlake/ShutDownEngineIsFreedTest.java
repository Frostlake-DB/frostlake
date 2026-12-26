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

package dev.frostlake;

import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An engine that was shut down and dropped is freed though every thread that used it lives on: the one that shut it
 * down, one of a pool that ran its statements, one that left a transaction open.
 */
public class ShutDownEngineIsFreedTest {

    /** How often a collection is asked for before an engine counts as kept; a freed one is gone after the first. */
    private static final int COLLECTIONS = 40;

    private static final String[] STATEMENTS = {
        "CREATE DATABASE d",
        "CREATE TABLE d.PUBLIC.t (a INT, b VARCHAR)",
        "INSERT INTO d.PUBLIC.t VALUES (1, 'x'), (2, 'y')",
        "SELECT a, SUM(a) OVER (PARTITION BY b ORDER BY a) FROM d.PUBLIC.t QUALIFY ROW_NUMBER() OVER (ORDER BY a) = 1",
        "MERGE INTO d.PUBLIC.t USING (SELECT 1 AS a, 'm' AS b) s ON t.a = s.a WHEN MATCHED THEN UPDATE SET b = s.b"
            + " WHEN NOT MATCHED THEN INSERT (a, b) VALUES (s.a, s.b)",
        "CREATE PROCEDURE d.PUBLIC.p() RETURNS INT LANGUAGE SQL AS 'BEGIN LET n INT := 1; RETURN n + 1; END'",
        "CALL d.PUBLIC.p()",
        "BEGIN LET n INT := (SELECT COUNT(*) FROM d.PUBLIC.t); RETURN n; END",
        "CREATE TASK d.PUBLIC.k SCHEDULE = '60 MINUTE' AS INSERT INTO d.PUBLIC.t VALUES (3, 'z')",
        "ALTER TASK d.PUBLIC.k RESUME",
        "EXECUTE TASK d.PUBLIC.k"
    };

    @TempDir
    Path directory;

    private final ReferenceQueue<DatabaseEngine> freed = new ReferenceQueue<DatabaseEngine>();

    private ExecutorService worker;

    @BeforeEach
    public void startWorker() {
        worker = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    public void stopWorker() {
        worker.shutdownNow();
    }

    private void onWorker(final DatabaseEngine engine, final boolean endsIt, final String... statements)
            throws Exception {
        worker.submit(new Callable<Object>() {
            @Override
            public Object call() {
                run(engine, statements);
                if (endsIt) {
                    engine.shutdown();
                }
                return null;
            }
        }).get();
    }

    private static void run(final DatabaseEngine engine, final String... statements) {
        for (final String statement : statements) {
            engine.execute(statement);
        }
    }

    /** How many of the engines are still reachable once collections had their chance to free them. */
    private int kept(final List<WeakReference<DatabaseEngine>> engines) throws InterruptedException {
        int left = engines.size();
        for (int i = 0; i < COLLECTIONS && left > 0; i++) {
            System.gc();
            while (left > 0 && freed.remove(100) != null) {
                left--;
            }
        }
        return left;
    }

    private WeakReference<DatabaseEngine> usedAndShutDownHere() {
        final DatabaseEngine engine = new DatabaseEngine();
        run(engine, STATEMENTS);
        engine.shutdown();
        return new WeakReference<DatabaseEngine>(engine, freed);
    }

    private WeakReference<DatabaseEngine> usedOnTheWorkerToo(final DatabaseEngine engine, final boolean workerEndsIt)
            throws Exception {
        run(engine, STATEMENTS);
        onWorker(engine, workerEndsIt, "SELECT * FROM d.PUBLIC.t", "CALL d.PUBLIC.p()", "BEGIN RETURN 1; END",
            "MERGE INTO d.PUBLIC.t USING (SELECT 1 AS a) s ON t.a = s.a WHEN MATCHED THEN DELETE");
        if (!workerEndsIt) {
            engine.shutdown();
        }
        return new WeakReference<DatabaseEngine>(engine, freed);
    }

    private WeakReference<DatabaseEngine> transactionLeftOpenOnTheWorker() throws Exception {
        final DatabaseEngine engine = new DatabaseEngine();
        run(engine, "CREATE DATABASE d", "CREATE TABLE d.PUBLIC.t (a INT)");
        onWorker(engine, false, "BEGIN TRANSACTION", "INSERT INTO d.PUBLIC.t VALUES (1)");
        engine.shutdown();
        return new WeakReference<DatabaseEngine>(engine, freed);
    }

    private EngineConfig logged(final String name) {
        final Properties properties = new Properties();
        properties.setProperty("persistence.enabled", "true");
        properties.setProperty("persistence.directory", directory.resolve(name).toString());
        properties.setProperty("durability.walEnabled", "true");
        return new EngineConfig(properties);
    }

    @Test
    public void theThreadThatUsedAndShutItDownKeepsNoEngine() throws Exception {
        final List<WeakReference<DatabaseEngine>> engines = new ArrayList<WeakReference<DatabaseEngine>>();
        for (int i = 0; i < 3; i++) {
            engines.add(usedAndShutDownHere());
        }
        assertEquals(0, kept(engines));
    }

    @Test
    public void anotherLivingThreadThatUsedItKeepsNoEngine() throws Exception {
        final List<WeakReference<DatabaseEngine>> engines = new ArrayList<WeakReference<DatabaseEngine>>();
        engines.add(usedOnTheWorkerToo(new DatabaseEngine(), false));
        engines.add(usedOnTheWorkerToo(new DatabaseEngine(), true));
        assertEquals(0, kept(engines));
    }

    @Test
    public void aTransactionLeftOpenOnALivingThreadKeepsNoEngine() throws Exception {
        final List<WeakReference<DatabaseEngine>> engines = new ArrayList<WeakReference<DatabaseEngine>>();
        engines.add(transactionLeftOpenOnTheWorker());
        assertEquals(0, kept(engines));
    }

    @Test
    public void anEngineThatLogsItsWritesIsFreedToo() throws Exception {
        final List<WeakReference<DatabaseEngine>> engines = new ArrayList<WeakReference<DatabaseEngine>>();
        engines.add(usedOnTheWorkerToo(new DatabaseEngine(logged("one")), false));
        assertEquals(0, kept(engines));
    }
}
