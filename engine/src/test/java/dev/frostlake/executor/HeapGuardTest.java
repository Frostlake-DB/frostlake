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

import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which statement a nearly full heap stops, and when none: the heap, the collections and what each statement's thread
 * allocates are told by hand.
 */
public class HeapGuardTest {

    private static final int PERCENT = 90;

    private final HeapByHand heap = new HeapByHand();
    private final HeapGuard guard = new HeapGuard(heap);
    private HeapGuard displaced;

    @BeforeEach
    public void guardByHand() {
        displaced = HeapGuard.use(guard);
    }

    @AfterEach
    public void putBack() {
        HeapGuard.use(displaced);
    }

    private GuardedStatement runs(final long thread) {
        return guard.watch(new StatementCancellation(0), PERCENT, thread, thread);
    }

    @Test
    public void theOneThatHoldsTheMostIsStoppedAlone() {
        final GuardedStatement small = runs(1);
        final GuardedStatement large = runs(2);
        heap.allocates(1, 200);
        heap.allocates(2, 700);
        heap.leaves(guard, 910, true);
        assertTrue(stoppedForMemory(large));
        assertFalse(stoppedForMemory(small));
        assertTrue(HeapGuard.isStopping());
    }

    private static boolean stoppedForMemory(final GuardedStatement statement) {
        return statement.token().isStoppedForMemory();
    }

    @Test
    public void aHeapFullOfGarbageStopsNothing() {
        final GuardedStatement one = runs(1);
        heap.allocates(1, 950);
        // A collection of a part of the heap says nothing of the garbage in the rest of it.
        heap.leaves(guard, 950, false);
        assertFalse(stoppedForMemory(one));
        heap.leaves(guard, 300, true);
        assertFalse(stoppedForMemory(one));
        heap.allocates(1, 590);
        heap.leaves(guard, 890, true);
        assertFalse(stoppedForMemory(one));
        heap.allocates(1, 20);
        heap.leaves(guard, 905, true);
        assertTrue(stoppedForMemory(one));
    }

    @Test
    public void aLongQueryThatKeepsNothingIsNotTakenForTheOneThatFillsTheHeap() {
        final GuardedStatement reader = runs(1);
        for (int i = 0; i < 50; i++) {
            heap.allocates(1, 500);
            heap.leaves(guard, 300, false);
        }
        final GuardedStatement filling = runs(2);
        for (int used = 400; used <= 900; used += 100) {
            // The reader goes on allocating five times as much as the one that keeps what it allocates.
            heap.allocates(1, 500);
            heap.allocates(2, 100);
            heap.leaves(guard, used, used == 900);
        }
        assertTrue(stoppedForMemory(filling));
        assertFalse(stoppedForMemory(reader));
    }

    @Test
    public void whereTheTablesFillTheHeapNoStatementIsStopped() {
        heap.leaves(guard, 900, true);
        final GuardedStatement first = runs(1);
        heap.leaves(guard, 920, true);
        for (int i = 0; i < 20; i++) {
            // It allocates more than is free, and what a collection leaves grows by next to nothing.
            heap.allocates(1, 200);
            heap.leaves(guard, 925 + i % 3, true);
        }
        assertFalse(stoppedForMemory(first));
        assertFalse(HeapGuard.isStopping());
    }

    @Test
    public void whatWasInTheHeapBeforeAStatementIsNotLaidToIt() {
        final GuardedStatement loading = runs(1);
        heap.allocates(1, 600);
        heap.leaves(guard, 600, false);
        HeapGuard.ended(loading);
        final GuardedStatement next = runs(2);
        heap.allocates(2, 310);
        heap.leaves(guard, 910, true);
        assertTrue(stoppedForMemory(next));
        assertTrue(next.heldBytes() <= 310L * 1024 * 1024);
    }

    @Test
    public void theNextIsStoppedOnlyOnceTheFirstIsGoneAndTheHeapIsFullStill() {
        final GuardedStatement first = runs(Thread.currentThread().getId());
        final GuardedStatement second = runs(-2);
        heap.allocates(Thread.currentThread().getId(), 500);
        heap.allocates(-2, 400);
        heap.leaves(guard, 900, true);
        assertTrue(stoppedForMemory(first));
        heap.leaves(guard, 910, true);
        assertFalse(stoppedForMemory(second));
        HeapGuard.ended(first);
        assertFalse(HeapGuard.isStopping());
        // The statement has its failure, and is being undone still.
        heap.leaves(guard, 910, true);
        assertFalse(stoppedForMemory(second));
        final long before = heap.nowMillis();
        heap.passes(5);
        HeapGuard.letGo();
        guard.collected(new HeapReading(HeapByHand.MAX, HeapByHand.MAX, true, before));
        assertFalse(stoppedForMemory(second), "that collection began before the first was gone");
        heap.leaves(guard, 910, true);
        assertTrue(stoppedForMemory(second));
    }

    @Test
    public void oneThatDoesNotEndIsNotWaitedForForEver() {
        final GuardedStatement deaf = runs(1);
        final GuardedStatement other = runs(2);
        heap.allocates(1, 500);
        heap.allocates(2, 400);
        heap.leaves(guard, 900, true);
        assertTrue(stoppedForMemory(deaf));
        heap.passes(9_000);
        heap.leaves(guard, 910, true);
        assertFalse(stoppedForMemory(other));
        heap.passes(2_000);
        heap.leaves(guard, 910, true);
        assertTrue(stoppedForMemory(other));
        HeapGuard.ended(other);
        HeapGuard.ended(deaf);
        assertFalse(HeapGuard.isStopping());
    }

    @Test
    public void whatShrankIsNotHeldAnyMore() {
        final GuardedStatement gone = runs(1);
        heap.allocates(1, 800);
        heap.leaves(guard, 800, false);
        heap.leaves(guard, 100, false);
        final GuardedStatement now = runs(2);
        heap.allocates(1, 400);
        heap.allocates(2, 800);
        heap.leaves(guard, 900, true);
        assertTrue(stoppedForMemory(now));
        assertFalse(stoppedForMemory(gone));
    }

    @Test
    public void whatShortStatementsLeaveBehindIsNotTakenFromTheLargeOne() {
        final GuardedStatement large = runs(1);
        heap.allocates(1, 700);
        heap.leaves(guard, 700, false);
        // Collection after collection, short statements beside it leave garbage that the next one sweeps away.
        for (int i = 0; i < 200; i++) {
            final GuardedStatement brief = runs(2);
            heap.allocates(1, 10);
            heap.allocates(2, 40);
            heap.leaves(guard, 750, false);
            HeapGuard.ended(brief);
            heap.leaves(guard, 701 + i / 2, true);
        }
        heap.allocates(1, 120);
        heap.leaves(guard, 900, true);
        assertTrue(stoppedForMemory(large));
        assertTrue(large.heldBytes() >= 600L * 1024 * 1024, "held " + large.heldBytes());
    }

    @Test
    public void anEngineChoosesWhetherAndWhen() {
        final EngineConfig off = new EngineConfig();
        off.setProperty(EngineConfig.PROP_QUERY_MEMORY_GUARD, "false");
        assertNull(HeapGuard.began(new StatementCancellation(0), off, null));
        assertTrue(new EngineConfig().isMemoryGuardEnabled());

        final EngineConfig later = new EngineConfig();
        later.setProperty(EngineConfig.PROP_QUERY_MEMORY_GUARD_PERCENT, "96");
        final GuardedStatement statement = HeapGuard.began(new StatementCancellation(0), later, null);
        heap.allocates(Thread.currentThread().getId(), 960);
        heap.leaves(guard, 950, true);
        assertFalse(stoppedForMemory(statement));
        heap.allocates(Thread.currentThread().getId(), 10);
        heap.leaves(guard, 960, true);
        assertTrue(stoppedForMemory(statement));
        HeapGuard.ended(statement);
    }

    @Test
    public void thisMachinesHeapIsRead() {
        final JvmHeapSource source = new JvmHeapSource();
        assertTrue(source.usedBytes() > 0);
        if (source.tells()) {
            assertTrue(source.nowMillis() > 0);
            final long before = source.allocatedBytes(Thread.currentThread().getId());
            final byte[] some = new byte[1 << 20];
            assertTrue(source.allocatedBytes(Thread.currentThread().getId()) - before >= some.length);
            source.look(guard);
        }
    }
}
