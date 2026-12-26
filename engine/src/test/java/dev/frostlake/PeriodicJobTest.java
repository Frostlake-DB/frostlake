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
import dev.frostlake.metastore.Catalog;
import dev.frostlake.persistence.AutoSaveGuard;
import dev.frostlake.persistence.PersistenceManager;
import dev.frostlake.storage.StorageEngine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a timer repeats goes on past a round that fails, one that ran out of memory or stack included. */
public class PeriodicJobTest {

    @TempDir
    private Path directory;

    @Test
    public void aRoundThatFailsLeavesTheNextToCome() throws InterruptedException {
        final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        final CountDownLatch rounds = new CountDownLatch(4);
        final AtomicInteger round = new AtomicInteger();
        try {
            timer.scheduleAtFixedRate(new PeriodicJob("The test's job", new Runnable() {
                @Override
                public void run() {
                    rounds.countDown();
                    switch (round.incrementAndGet()) {
                        case 1:
                            throw new OutOfMemoryError("as if the heap were full");
                        case 2:
                            throw new NoClassDefFoundError("as if a class were missing");
                        case 3:
                            throw new IllegalStateException("as any failure");
                        default:
                            break;
                    }
                }
            }), 1, 1, TimeUnit.MILLISECONDS);
            assertTrue(rounds.await(20, TimeUnit.SECONDS), "the job stopped after round " + round.get());
        } finally {
            timer.shutdownNow();
        }
    }

    @Test
    public void anAutoSaveThatRunsOutOfMemoryIsMadeAtTheNextInterval() throws Exception {
        Files.createDirectories(directory.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, directory.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_SAVE_INTERVAL_SECONDS, "1");
        final PersistenceManager manager = new PersistenceManager(config);
        final CountDownLatch saves = new CountDownLatch(2);
        try {
            manager.startAutoSave(new Catalog(), new StorageEngine(), new AutoSaveGuard() {
                @Override
                public void runAlone(final Runnable save) {
                    saves.countDown();
                    if (saves.getCount() == 1) {
                        throw new OutOfMemoryError("as if the heap were full");
                    }
                }
            });
            // One change, before the save that fails: the next save is owed it.
            manager.noteStatementExecuted();
            assertTrue(saves.await(30, TimeUnit.SECONDS), "no save was tried after the one that failed");
        } finally {
            manager.stopAutoSave();
        }
    }
}
