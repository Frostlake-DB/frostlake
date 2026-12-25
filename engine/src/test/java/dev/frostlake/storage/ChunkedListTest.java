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
package dev.frostlake.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * A snapshot list holds what its list held when it was taken, whatever changed the list before and after, while
 * sharing with the snapshot before it every chunk that holds what it held: an append to a long list copies its last
 * chunk alone, an element replaced where it stands its own chunk, one that comes or goes in the middle the chunks from
 * there on, and no change nothing.
 */
public class ChunkedListTest {

    private static ChunkedList<Integer> take(final TrackedList<Integer> live, final ChunkedList<Integer> before) {
        return ChunkedList.of(live, before, live.takeChangedFrom());
    }

    @Test
    public void everySnapshotHoldsItsOwnStateThroughRandomChanges() {
        final Random random = new Random(20261129L);
        final TrackedList<Integer> live = new TrackedList<Integer>();
        final List<ChunkedList<Integer>> taken = new ArrayList<>();
        final List<List<Integer>> expected = new ArrayList<>();
        ChunkedList<Integer> last = null;
        int next = 0;
        for (int step = 0; step < 600; step++) {
            final int changes = random.nextInt(4);
            for (int change = 0; change < changes; change++) {
                final int kind = random.nextInt(100);
                if (kind < 45 || live.isEmpty()) {
                    final int many = random.nextInt(40) == 0 ? 1500 : 1 + random.nextInt(30);
                    for (int i = 0; i < many; i++) {
                        live.add(Integer.valueOf(next++));
                    }
                } else if (kind < 60) {
                    live.set(random.nextInt(live.size()), Integer.valueOf(next++));
                } else if (kind < 75) {
                    live.remove(random.nextInt(live.size()));
                } else if (kind < 82) {
                    live.add(random.nextInt(live.size() + 1), Integer.valueOf(next++));
                } else if (kind < 90) {
                    final List<Integer> more = new ArrayList<>();
                    for (int i = 0; i < 700; i++) {
                        more.add(Integer.valueOf(next++));
                    }
                    live.addAll(more);
                } else if (kind < 96) {
                    // An iterator's removal and a sub-list's clearing change the list as its own methods do.
                    final Iterator<Integer> each = live.iterator();
                    while (each.hasNext()) {
                        if (each.next().intValue() % 5 == 0) {
                            each.remove();
                        }
                    }
                    if (live.size() > 10) {
                        live.subList(live.size() / 2, live.size() / 2 + 3).clear();
                    }
                } else if (kind < 98) {
                    final List<Integer> kept = new ArrayList<>(live.subList(0, live.size() / 2));
                    live.clear();
                    live.addAll(kept);
                } else {
                    live.clear();
                }
            }
            last = take(live, last);
            taken.add(last);
            expected.add(new ArrayList<>(live));
            assertEquals(expected.get(step), last, "step " + step);
        }
        for (int step = 0; step < taken.size(); step++) {
            assertEquals(expected.get(step), taken.get(step), "the snapshot of step " + step + " afterwards");
        }
    }

    @Test
    public void anAppendCopiesTheLastChunkAlone() {
        final TrackedList<Integer> live = new TrackedList<Integer>();
        for (int i = 0; i < 10 * ChunkedList.CHUNK + 7; i++) {
            live.add(Integer.valueOf(i));
        }
        final ChunkedList<Integer> first = take(live, null);
        live.add(Integer.valueOf(-1));
        final ChunkedList<Integer> second = take(live, first);
        assertEquals(10, second.chunksSharedWith(first));
        assertEquals(first.size() + 1, second.size());
        assertEquals(Integer.valueOf(-1), second.get(second.size() - 1));
    }

    @Test
    public void anElementReplacedCopiesItsChunkAndOneThatGoesTheChunksFromThereOn() {
        final TrackedList<Integer> live = new TrackedList<Integer>();
        for (int i = 0; i < 10 * ChunkedList.CHUNK; i++) {
            live.add(Integer.valueOf(i));
        }
        final ChunkedList<Integer> first = take(live, null);
        live.set(4 * ChunkedList.CHUNK + 3, Integer.valueOf(-1));
        final ChunkedList<Integer> second = take(live, first);
        assertEquals(9, second.chunksSharedWith(first));
        assertEquals(4 * ChunkedList.CHUNK, second.leadingSharedWith(first));
        live.remove(7 * ChunkedList.CHUNK);
        final ChunkedList<Integer> third = take(live, second);
        assertEquals(7, third.chunksSharedWith(second));
        assertEquals(Integer.valueOf(4 * ChunkedList.CHUNK + 3), first.get(4 * ChunkedList.CHUNK + 3));
        assertEquals(Integer.valueOf(-1), second.get(4 * ChunkedList.CHUNK + 3));
    }

    @Test
    public void everyChunkSharedHoldsWhatTheListHoldsAfterElementsAreReplacedAndMoved() {
        final Random random = new Random(20261225L);
        final TrackedList<Integer> live = new TrackedList<Integer>();
        for (int i = 0; i < 12 * ChunkedList.CHUNK + 100; i++) {
            live.add(Integer.valueOf(i));
        }
        ChunkedList<Integer> last = take(live, null);
        int next = 1_000_000;
        int shared = 0;
        for (int step = 0; step < 400; step++) {
            for (int change = random.nextInt(4); change > 0; change--) {
                final int kind = random.nextInt(10);
                if (kind < 7) {
                    live.set(random.nextInt(live.size()), Integer.valueOf(next++));
                } else if (kind == 7) {
                    live.remove(live.size() / 2 + random.nextInt(live.size() / 2));
                } else {
                    live.add(live.size() - random.nextInt(live.size() / 3), Integer.valueOf(next++));
                }
            }
            final ChunkedList<Integer> taken = take(live, last);
            assertEquals(new ArrayList<>(live), taken, "step " + step);
            shared += taken.chunksSharedWith(last) * ChunkedList.CHUNK > taken.leadingSharedWith(last) ? 1 : 0;
            last = taken;
        }
        assertTrue(shared > 100, "chunks past the first change were shared in " + shared + " steps");
    }

    @Test
    public void noChangeIsTheSameListAndASnapshotTakesNone() {
        final TrackedList<Integer> live = new TrackedList<Integer>();
        for (int i = 0; i < 3000; i++) {
            live.add(Integer.valueOf(i));
        }
        final ChunkedList<Integer> first = take(live, null);
        assertSame(first, take(live, first));
        assertThrows(UnsupportedOperationException.class, new Executable() {
            @Override
            public void execute() {
                first.add(Integer.valueOf(1));
            }
        });
        assertThrows(UnsupportedOperationException.class, new Executable() {
            @Override
            public void execute() {
                first.set(0, Integer.valueOf(1));
            }
        });
        assertTrue(take(new TrackedList<Integer>(), null).isEmpty());
    }
}
