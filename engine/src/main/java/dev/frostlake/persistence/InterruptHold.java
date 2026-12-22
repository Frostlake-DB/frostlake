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

/**
 * Keeps a thread's interrupt flag out of the engine's durable writes. A file channel entered by a thread whose flag
 * is set is closed by the platform instead of used, which would fail the write for a reason that has nothing to do
 * with the disk; so a durable write takes the flag down while it runs and puts it back when it ends, for the caller
 * to find as it was.
 */
public final class InterruptHold {

    private InterruptHold() {
    }

    /**
     * Takes the calling thread's interrupt flag down for the length of a durable write.
     *
     * @return whether the flag was set, to hand to {@link #giveBack}
     */
    public static boolean take() {
        return Thread.interrupted();
    }

    /**
     * Sets the calling thread's interrupt flag again when {@link #take} found it set.
     *
     * @param taken what {@link #take} answered
     */
    public static void giveBack(final boolean taken) {
        if (taken) {
            Thread.currentThread().interrupt();
        }
    }
}
