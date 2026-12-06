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
 * A DML statement that computes its changes beside other sessions' statements, and takes the engine's data alone
 * only to apply them. Its changes go to its transaction's write set, which no other session reads; other statements
 * of its kind apply theirs meanwhile, so what it reads may move under it. When it has computed its changes it takes
 * the data alone and looks whether any table it read was written since it first read it. If none was, the changes
 * are what a statement run alone at that moment would have computed, and they commit; if one was, they are dropped
 * and the statement runs again, holding the data. A failure is judged the same way, since rows that moved under a
 * statement may fail it. Either way everything after the computation - the commit, the log, a failure's undoing -
 * runs with the data held alone: beside no request that reads and no other statement's commit.
 */
public final class OptimisticWrite {

    private static final ThreadLocal<OptimisticWriteGate> GATES = new ThreadLocal<OptimisticWriteGate>();

    /** How many statements took the data having computed their changes, and how many of them found them stale. */
    private static final AtomicLong SETTLED = new AtomicLong();
    private static final AtomicLong STALE = new AtomicLong();

    private OptimisticWrite() {
    }

    /**
     * How many statements, on every engine of the process, computed their changes beside others and came to apply
     * them.
     *
     * @return the count
     */
    public static long settledCount() {
        return SETTLED.get();
    }

    /**
     * How many of those statements found a table they read written meanwhile, and ran again.
     *
     * @return the count
     */
    public static long staleCount() {
        return STALE.get();
    }

    /**
     * The request running on this thread computes its changes sharing the engine.
     *
     * @param gate how it takes the engine alone
     */
    public static void begin(final OptimisticWriteGate gate) {
        GATES.set(gate);
        StatementReadSet.begin();
    }

    /** The request running on this thread has ended. */
    public static void end() {
        GATES.remove();
        StatementReadSet.end();
    }

    /**
     * How the request running on this thread takes the engine's data alone.
     *
     * @return the gate, or null for a request that holds the engine alone or is none of a shared engine's
     */
    public static OptimisticWriteGate gate() {
        return GATES.get();
    }

    /**
     * Whether the statement running on this thread still shares the engine.
     *
     * @return true while it computes beside other sessions' statements
     */
    public static boolean computing() {
        final OptimisticWriteGate gate = GATES.get();
        return gate != null && !gate.isExclusive();
    }

    /**
     * The statement has computed its changes: it takes the engine alone, and holds it from here on.
     *
     * @return whether what it computed still holds - true too for a statement that ran alone all along
     */
    public static boolean settle() {
        final OptimisticWriteGate gate = GATES.get();
        if (gate == null || gate.isExclusive()) {
            return true;
        }
        gate.takeExclusive();
        final boolean holds = StatementReadSet.unchanged();
        StatementReadSet.end();
        SETTLED.incrementAndGet();
        if (!holds) {
            STALE.incrementAndGet();
        }
        return holds;
    }

    /** The statement takes the engine alone whatever it computed: it failed, or it must wait for a lock. */
    public static void takeExclusive() {
        final OptimisticWriteGate gate = GATES.get();
        if (gate != null && !gate.isExclusive()) {
            gate.takeExclusive();
            StatementReadSet.end();
        }
    }
}
