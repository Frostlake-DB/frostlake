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

import dev.frostlake.storage.StatementReadSet;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A query that reads without holding the engine's data, so that no statement of another session waits for it to
 * apply its changes. Those statements apply while the query reads, so what it reads may move under it: once it has
 * its rows it looks whether any table it read was written since it first read it, or was being written then. If none
 * was, its rows are what a query run at that moment holding the data would have answered. If one was, the rows - or
 * the failure, which rows moving under a query may have caused - are dropped and the query runs again, this time
 * holding the data as every query did before.
 */
public final class OptimisticRead {

    private static final ThreadLocal<OptimisticReadGate> GATES = new ThreadLocal<OptimisticReadGate>();

    /** How deep the thread is in queries: a query a query runs inside itself is part of the outer one's reading. */
    private static final ThreadLocal<int[]> DEPTH = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };

    /** How many queries found something they had read written meanwhile, and read again holding the data. */
    private static final AtomicLong RAN_AGAIN = new AtomicLong();

    private OptimisticRead() {
    }

    /**
     * How many queries, in this JVM, read again holding the data because something they had read without it was
     * written meanwhile: what a test counts.
     *
     * @return the count
     */
    public static long ranAgainCount() {
        return RAN_AGAIN.get();
    }

    /**
     * A query begins on this thread.
     *
     * @return whether it is the outermost, the one that judges what was read once it has its rows
     */
    public static boolean enterQuery() {
        return DEPTH.get()[0]++ == 0;
    }

    /** The query that last began on this thread has ended. */
    public static void leaveQuery() {
        DEPTH.get()[0]--;
    }

    /**
     * The request running on this thread reads without holding the engine's data.
     *
     * @param gate how it comes to hold the data
     */
    public static void begin(final OptimisticReadGate gate) {
        GATES.set(gate);
        StatementReadSet.begin();
    }

    /** The request running on this thread has ended. */
    public static void end() {
        GATES.remove();
        StatementReadSet.end();
    }

    /**
     * Whether what the query running on this thread has read so far still holds. Where it does not, the request holds
     * the engine's data from here on, and what it reads again holds.
     *
     * @return true when the rows read hold - true too for a request that held the data all along
     */
    public static boolean holds() {
        final OptimisticReadGate gate = GATES.get();
        if (gate == null || gate.holdsData()) {
            return true;
        }
        if (StatementReadSet.unchanged()) {
            return true;
        }
        RAN_AGAIN.incrementAndGet();
        gate.holdData();
        StatementReadSet.end();
        return false;
    }
}
