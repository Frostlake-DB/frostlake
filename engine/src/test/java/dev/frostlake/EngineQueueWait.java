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

import java.util.concurrent.TimeUnit;

/**
 * Waits until a thread waits for an engine's lock, to share the engine or to take it alone - at the gate of the
 * lock's phases or in its queue: what a test of an interleaving looks at before it lets the holder go on.
 */
public final class EngineQueueWait {

    private EngineQueueWait() {
    }

    /**
     * Looks until a thread waits for the engine.
     *
     * @param engine the engine, one that serves its clients under its locks
     * @param thread the thread
     * @throws AssertionError where the thread ends, or does not come to wait within two minutes
     */
    public static void untilQueued(final DatabaseEngine engine, final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (engine.access().engineLock().waits(thread)) {
                return;
            }
            if (!thread.isAlive()) {
                throw new AssertionError("The thread \"" + thread.getName()
                    + "\" ended where it should wait for the engine");
            }
            Thread.yield();
        }
        throw new AssertionError("The thread \"" + thread.getName() + "\" never came to wait for the engine");
    }

    /**
     * Whether the engine's scheduled refreshes, and a refresh sent for itself, share the engine: there a statement
     * that changes nothing of the catalog does not wait for one.
     *
     * @param engine the engine
     * @return true where a refresh takes of the data what each of its steps needs, and not the engine alone
     */
    public static boolean refreshesShare(final DatabaseEngine engine) {
        return engine.access().refreshesSharing();
    }

    /**
     * Looks until a thread waits for the engine, or has ended without having to.
     *
     * @param engine the engine, one that serves its clients under its locks
     * @param thread the thread
     * @throws AssertionError where the thread does neither within two minutes
     */
    public static void untilQueuedOrEnded(final DatabaseEngine engine, final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (engine.access().engineLock().waits(thread) || !thread.isAlive()) {
                return;
            }
            Thread.yield();
        }
        throw new AssertionError("The thread \"" + thread.getName() + "\" neither ended nor came to wait for the"
            + " engine");
    }
}
