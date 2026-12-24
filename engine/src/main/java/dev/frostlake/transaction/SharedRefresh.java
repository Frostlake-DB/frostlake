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
package dev.frostlake.transaction;

/**
 * The request running on a thread refreshes a dynamic table sharing the engine (see {@link SharedRefreshHolds}):
 * an ALTER DYNAMIC TABLE … REFRESH a session sends for itself, and the scheduler's refreshes of its due tables.
 * Any other statement that refreshes one - in a block, in a transaction, a CREATE - holds what it held before.
 */
public final class SharedRefresh {

    private static final ThreadLocal<SharedRefreshHolds> HOLDS = new ThreadLocal<SharedRefreshHolds>();

    private SharedRefresh() {
    }

    /**
     * The request running on this thread refreshes sharing the engine.
     *
     * @param holds how it takes what each step needs
     * @return what was bound before, to hand to {@link #end}
     */
    public static SharedRefreshHolds begin(final SharedRefreshHolds holds) {
        final SharedRefreshHolds displaced = HOLDS.get();
        HOLDS.set(holds);
        return displaced;
    }

    /**
     * The request {@link #begin} was called for has ended.
     *
     * @param displaced what {@link #begin} answered
     */
    public static void end(final SharedRefreshHolds displaced) {
        if (displaced == null) {
            HOLDS.remove();
        } else {
            HOLDS.set(displaced);
        }
    }

    /**
     * How the request running on this thread takes what a refresh's steps need.
     *
     * @return the holds, or null for a request that holds what a refresh needs already
     */
    public static SharedRefreshHolds holds() {
        return HOLDS.get();
    }
}
