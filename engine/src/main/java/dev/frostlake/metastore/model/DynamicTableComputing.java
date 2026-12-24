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
package dev.frostlake.metastore.model;

import java.util.concurrent.CountDownLatch;

/**
 * A refresh of a dynamic table that computes with the engine let go: the table carries one while its refresh
 * computes, from the look that began it to the moment the refresh holds the engine again. Another refresh of the
 * table that meets it waits for its end where it can wait holding nothing, and reads then what it left; one that
 * cannot wait refreshes the table beside it, changing nothing the computation reads (see
 * {@link DynamicTable#computing()}).
 */
public final class DynamicTableComputing {

    private final CountDownLatch ended = new CountDownLatch(1);
    private final Thread owner = Thread.currentThread();

    /**
     * Whether the calling thread is the one whose refresh this is.
     *
     * @return false for a refresh of another thread that meets it
     */
    public boolean isOwn() {
        return owner == Thread.currentThread();
    }

    /** The computation is over and its thread holds the engine again. */
    void end() {
        ended.countDown();
    }

    /**
     * Waits until the computation is over, through an interrupt, which the thread keeps. The caller holds nothing
     * the computing thread waits for.
     */
    public void awaitEnd() {
        boolean interrupted = false;
        while (true) {
            try {
                ended.await();
                break;
            } catch (final InterruptedException interruption) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
