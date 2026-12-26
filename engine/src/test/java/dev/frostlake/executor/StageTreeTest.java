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
package dev.frostlake.executor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Deleting an engine's stages while something else deletes them too: at the exit of a JVM the engine's shutdown and
 * its own shutdown hook both do, at the same time.
 */
public class StageTreeTest {

    private static final int ROUNDS = 20;

    private static void fill(final Path root) throws IOException {
        for (int directory = 0; directory < 30; directory++) {
            final Path deep = Files.createDirectories(root.resolve("stage" + directory).resolve("sub"));
            for (int file = 0; file < 10; file++) {
                Files.writeString(deep.resolve("f" + file), "x");
            }
        }
    }

    @Test
    public void twoDeletionsOfOneTreeAtOnceBothEndWell(@TempDir final Path dir) throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            final Path root = dir.resolve("engine-" + round);
            fill(root);
            final CyclicBarrier together = new CyclicBarrier(2);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final Thread thread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            together.await(30, TimeUnit.SECONDS);
                            StageTree.delete(root);
                        } catch (final Exception e) {
                            failure.set(e);
                        }
                    }
                });
                threads.add(thread);
                thread.start();
            }
            for (final Thread thread : threads) {
                thread.join(TimeUnit.SECONDS.toMillis(60));
                assertFalse(thread.isAlive(), "a deletion never ended");
            }
            assertNull(failure.get());
            assertFalse(Files.exists(root), "round " + round);
        }
    }

    @Test
    public void aTreeThatIsNotThereIsLeftAlone(@TempDir final Path dir) throws IOException {
        StageTree.delete(dir.resolve("none"));
        final Path file = Files.writeString(dir.resolve("file"), "x");
        StageTree.delete(file);
        assertFalse(Files.notExists(file), "a file is no stage directory");
    }
}
