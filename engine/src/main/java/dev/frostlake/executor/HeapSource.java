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

/**
 * Where a {@link HeapGuard} learns of the heap and of what threads allocate: the JVM's own beans, or a test's hand.
 */
interface HeapSource {

    /** Whether this JVM tells; a guard of one that does not watches nothing. */
    boolean tells();

    /**
     * Tells the guard, by {@link HeapGuard#collected}, of the garbage collections since the last look, or of the last
     * ones where there were many.
     *
     * @param guard the guard
     */
    void look(HeapGuard guard);

    /**
     * What a thread has allocated since it started.
     *
     * @param threadId the thread's id
     * @return the bytes, or a negative number for a thread that has ended
     */
    long allocatedBytes(long threadId);

    /** What the heap holds now, garbage included. */
    long usedBytes();

    /** The clock collections are timed by, in milliseconds. */
    long nowMillis();
}
