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
 * A snapshot of a table's row identities holds what the table held when it was taken, whatever changed them before
 * and after, while sharing with the snapshot before it every chunk below the lowest position changed in between.
 * Identities that lie close together and ones that lie far apart, negative ones included, read back the same.
 */
public class ChunkedIdsTest {

    private static ChunkedIds take(final TrackedIds live, final ChunkedIds before) {
        return ChunkedIds.of(live, before, live.takeChangedFrom());
    }

    /** Mostly a running number, now and then one far from every other, so the list holds both kinds. */
    private static long id(final long next) {
        if (next % 997 == 3) {
            return Long.MAX_VALUE - next;
        }
        if (next % 1499 == 5) {
            return Long.MIN_VALUE + next;
        }
        return 5_000_000_000L + next;
    }

    @Test
    public void identitiesFarApartAndNegativeReadBackWhole() {
        final TrackedIds live = new TrackedIds();
        final long[] ids = {7L, 8L, -3L, 7L + Integer.MAX_VALUE, 8L + Integer.MAX_VALUE, Long.MAX_VALUE,
            Long.MIN_VALUE, 0L, 7L + Integer.MIN_VALUE, 6L + Integer.MIN_VALUE};
        final List<Long> expected = new ArrayList<>();
        ChunkedIds last = null;
        for (final long id : ids) {
            live.addLong(id);
            expected.add(Long.valueOf(id));
            assertEquals(expected, live);
            last = take(live, last);
            assertEquals(expected, last);
            assertEquals(id, last.getLong(last.size() - 1));
            assertEquals(id, live.getLong(live.size() - 1));
        }
        live.clear();
        live.addLong(Long.MIN_VALUE);
        live.addLong(Long.MIN_VALUE + 5);
        live.addLong(Long.MAX_VALUE);
        assertEquals(List.of(Long.valueOf(Long.MIN_VALUE), Long.valueOf(Long.MIN_VALUE + 5),
            Long.valueOf(Long.MAX_VALUE)), live);
    }

    @Test
    public void everySnapshotHoldsItsOwnStateThroughRandomChanges() {
        final Random random = new Random(20261129L);
        final TrackedIds live = new TrackedIds();
        final List<ChunkedIds> taken = new ArrayList<>();
        final List<List<Long>> expected = new ArrayList<>();
        ChunkedIds last = null;
        long next = 0;
        for (int step = 0; step < 600; step++) {
            final int changes = random.nextInt(4);
            for (int change = 0; change < changes; change++) {
                final int kind = random.nextInt(100);
                if (kind < 45 || live.isEmpty()) {
                    final int many = random.nextInt(40) == 0 ? 1500 : 1 + random.nextInt(30);
                    for (int i = 0; i < many; i++) {
                        live.add(Long.valueOf(id(next++)));
                    }
                } else if (kind < 60) {
                    live.set(random.nextInt(live.size()), Long.valueOf(id(next++)));
                } else if (kind < 75) {
                    live.remove(random.nextInt(live.size()));
                } else if (kind < 82) {
                    live.add(random.nextInt(live.size() + 1), Long.valueOf(id(next++)));
                } else if (kind < 90) {
                    final List<Long> more = new ArrayList<>();
                    for (int i = 0; i < 700; i++) {
                        more.add(Long.valueOf(id(next++)));
                    }
                    live.addAll(more);
                } else if (kind < 96) {
                    // An iterator's removal and a sub-list's clearing change the list as its own methods do.
                    final Iterator<Long> each = live.iterator();
                    while (each.hasNext()) {
                        if (each.next().longValue() % 5 == 0) {
                            each.remove();
                        }
                    }
                    if (live.size() > 10) {
                        live.subList(live.size() / 2, live.size() / 2 + 3).clear();
                    }
                } else if (kind < 98) {
                    final List<Long> kept = new ArrayList<>(live.subList(0, live.size() / 2));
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
        final TrackedIds live = new TrackedIds();
        for (int i = 0; i < 10 * ChunkedIds.CHUNK + 7; i++) {
            live.add(Long.valueOf(i));
        }
        final ChunkedIds first = take(live, null);
        live.add(Long.valueOf(-1));
        final ChunkedIds second = take(live, first);
        assertEquals(10, second.chunksSharedWith(first));
        assertEquals(first.size() + 1, second.size());
        assertEquals(Long.valueOf(-1), second.get(second.size() - 1));
    }

    @Test
    public void aChangeInTheMiddleCopiesFromItsChunkOn() {
        final TrackedIds live = new TrackedIds();
        for (int i = 0; i < 10 * ChunkedIds.CHUNK; i++) {
            live.add(Long.valueOf(i));
        }
        final ChunkedIds first = take(live, null);
        live.set(4 * ChunkedIds.CHUNK + 3, Long.valueOf(-1));
        final ChunkedIds second = take(live, first);
        assertEquals(4, second.chunksSharedWith(first));
        live.remove(7 * ChunkedIds.CHUNK);
        final ChunkedIds third = take(live, second);
        assertEquals(7, third.chunksSharedWith(second));
        assertEquals(Long.valueOf(4 * ChunkedIds.CHUNK + 3), first.get(4 * ChunkedIds.CHUNK + 3));
        assertEquals(Long.valueOf(-1), second.get(4 * ChunkedIds.CHUNK + 3));
    }

    @Test
    public void noChangeIsTheSameListAndASnapshotTakesNone() {
        final TrackedIds live = new TrackedIds();
        for (int i = 0; i < 3000; i++) {
            live.add(Long.valueOf(i));
        }
        final ChunkedIds first = take(live, null);
        assertSame(first, take(live, first));
        assertThrows(UnsupportedOperationException.class, new Executable() {
            @Override
            public void execute() {
                first.add(Long.valueOf(1));
            }
        });
        assertThrows(UnsupportedOperationException.class, new Executable() {
            @Override
            public void execute() {
                first.set(0, Long.valueOf(1));
            }
        });
        assertTrue(take(new TrackedIds(), null).isEmpty());
    }
}
