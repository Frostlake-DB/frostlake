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
 * The heap as a garbage collection left it, which is what a {@link HeapGuard} judges by.
 */
final class HeapReading {

    private final long usedBytes;
    private final long maxBytes;
    private final boolean liveOnly;
    private final long beganMillis;

    /**
     * One collection's reading.
     *
     * @param usedBytes   what the heap held once the collection had ended
     * @param maxBytes    the most the heap may hold
     * @param liveOnly    whether the collection went through the whole heap, so that what it left is in use and none of
     *                    it garbage
     * @param beganMillis when the collection began, on the clock of {@link HeapSource#nowMillis()}
     */
    HeapReading(final long usedBytes, final long maxBytes, final boolean liveOnly, final long beganMillis) {
        this.usedBytes = usedBytes;
        this.maxBytes = maxBytes;
        this.liveOnly = liveOnly;
        this.beganMillis = beganMillis;
    }

    long usedBytes() {
        return usedBytes;
    }

    long maxBytes() {
        return maxBytes;
    }

    boolean isLiveOnly() {
        return liveOnly;
    }

    long beganMillis() {
        return beganMillis;
    }
}
