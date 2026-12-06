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

import java.util.AbstractList;
import java.util.Arrays;
import java.util.RandomAccess;

/**
 * A table's row identities, held as numbers rather than as objects, in a list that knows where it was last changed
 * as {@link TrackedList} does. The identities a table hands out lie close together, so each is kept as its distance
 * from the first one in four bytes; a table holding identities further apart than that keeps them whole.
 *
 * <p>Not safe for use by several threads on its own; the table that owns one guards it.
 */
final class TrackedIds extends AbstractList<Long> implements RandomAccess {

    private static final int[] NONE = new int[0];

    /** What a near identity is the distance from. */
    private long base;
    /** Each identity's distance from {@link #base}, while {@link #far} is null. */
    private int[] near = NONE;
    /** The identities whole, once one lay too far from the base; null until then. */
    private long[] far;
    private int size;
    private int changedFrom = TrackedList.UNCHANGED;

    /**
     * The identity at a position.
     *
     * @param index the position
     * @return the identity
     */
    long getLong(final int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " of a list of " + size);
        }
        return far != null ? far[index] : base + near[index];
    }

    /**
     * Adds an identity at the end.
     *
     * @param id the identity
     */
    void addLong(final long id) {
        insert(size, id);
    }

    @Override
    public Long get(final int index) {
        return Long.valueOf(getLong(index));
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public Long set(final int index, final Long element) {
        final long before = getLong(index);
        store(index, element.longValue());
        touch(index);
        return Long.valueOf(before);
    }

    @Override
    public void add(final int index, final Long element) {
        if (index < 0 || index > size) {
            throw new IndexOutOfBoundsException("Index " + index + " of a list of " + size);
        }
        insert(index, element.longValue());
    }

    @Override
    public Long remove(final int index) {
        final long removed = getLong(index);
        final int after = size - index - 1;
        if (after > 0) {
            if (far != null) {
                System.arraycopy(far, index + 1, far, index, after);
            } else {
                System.arraycopy(near, index + 1, near, index, after);
            }
        }
        size--;
        touch(index);
        modCount++;
        return Long.valueOf(removed);
    }

    @Override
    public void clear() {
        if (size > 0) {
            size = 0;
            near = NONE;
            far = null;
            touch(0);
            modCount++;
        }
    }

    /**
     * Drops every identity from a position on, leaving the ones before it unchanged.
     *
     * @param newSize the position, the list's size afterwards
     */
    void truncate(final int newSize) {
        if (newSize < size) {
            size = newSize;
            touch(newSize);
            modCount++;
        }
    }

    /**
     * The identities from one position up to another in a new array: their distances from {@link #base()} as an
     * {@code int[]}, or the identities whole as a {@code long[]}.
     *
     * @param from the first position
     * @param to   the position after the last
     * @return the array
     */
    Object copyOf(final int from, final int to) {
        return far != null ? (Object) Arrays.copyOfRange(far, from, to) : Arrays.copyOfRange(near, from, to);
    }

    /** What the distances {@link #copyOf} answers are from. */
    long base() {
        return base;
    }

    /**
     * The lowest position changed since this was last asked, {@link TrackedList#UNCHANGED} when none was; the list
     * counts as unchanged from here on.
     *
     * @return the position
     */
    int takeChangedFrom() {
        final int from = changedFrom;
        changedFrom = TrackedList.UNCHANGED;
        return from;
    }

    private void insert(final int index, final long id) {
        if (size == 0 && far == null) {
            base = id;
        }
        final int held = far != null ? far.length : near.length;
        if (size == held) {
            final int room = Math.max(8, held + (held >> 1));
            if (far != null) {
                far = Arrays.copyOf(far, room);
            } else {
                near = Arrays.copyOf(near, room);
            }
        }
        if (index < size) {
            if (far != null) {
                System.arraycopy(far, index, far, index + 1, size - index);
            } else {
                System.arraycopy(near, index, near, index + 1, size - index);
            }
        }
        size++;
        store(index, id);
        touch(index);
        modCount++;
    }

    /** Writes an identity over a position, keeping every identity whole from the first that lies too far. */
    private void store(final int index, final long id) {
        if (far == null) {
            final long distance = id - base;
            if (distance == (int) distance && ((id ^ base) >= 0 || (id ^ distance) >= 0)) {
                near[index] = (int) distance;
                return;
            }
            final long[] whole = new long[near.length];
            for (int i = 0; i < size; i++) {
                whole[i] = base + near[i];
            }
            far = whole;
            near = NONE;
        }
        far[index] = id;
    }

    private void touch(final int index) {
        if (index < changedFrom) {
            changedFrom = index;
        }
    }
}
