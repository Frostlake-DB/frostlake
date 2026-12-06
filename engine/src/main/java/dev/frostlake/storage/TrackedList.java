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
import java.util.ArrayList;
import java.util.Collection;
import java.util.RandomAccess;

/**
 * A list that knows where it was last changed: the lowest position a change touched since the mark was last taken.
 * Everything below that position is as it was, so a snapshot of the list need copy only what lies from there on
 * (see {@link ChunkedList}). Every way of changing a list goes through the few methods here - an iterator's
 * removal, a bulk operation and a sub-list's included - so no change goes unmarked.
 *
 * <p>Not safe for use by several threads on its own; the table that owns one guards it.
 *
 * @param <T> what the list holds
 */
final class TrackedList<T> extends AbstractList<T> implements RandomAccess {

    /** The mark of a list nothing has changed. */
    static final int UNCHANGED = Integer.MAX_VALUE;

    private final ArrayList<T> held = new ArrayList<T>();
    private int changedFrom = UNCHANGED;

    @Override
    public T get(final int index) {
        return held.get(index);
    }

    @Override
    public int size() {
        return held.size();
    }

    @Override
    public T set(final int index, final T element) {
        final T before = held.set(index, element);
        touch(index);
        return before;
    }

    @Override
    public void add(final int index, final T element) {
        held.add(index, element);
        touch(index);
        modCount++;
    }

    @Override
    public T remove(final int index) {
        final T removed = held.remove(index);
        touch(index);
        modCount++;
        return removed;
    }

    @Override
    public boolean addAll(final Collection<? extends T> elements) {
        final int before = held.size();
        final boolean changed = held.addAll(elements);
        if (changed) {
            touch(before);
            modCount++;
        }
        return changed;
    }

    @Override
    public void clear() {
        if (!held.isEmpty()) {
            held.clear();
            touch(0);
            modCount++;
        }
    }

    /**
     * Drops every element from a position on, leaving the ones before it unchanged.
     *
     * @param newSize the position, the list's size afterwards
     */
    void truncate(final int newSize) {
        if (newSize < held.size()) {
            held.subList(newSize, held.size()).clear();
            touch(newSize);
            modCount++;
        }
    }

    @Override
    public Object[] toArray() {
        return held.toArray();
    }

    /** The elements from one position up to another, in a new array. */
    Object[] copyOf(final int from, final int to) {
        return held.subList(from, to).toArray();
    }

    /**
     * The lowest position changed since this was last asked, {@link #UNCHANGED} when none was; the list counts as
     * unchanged from here on.
     *
     * @return the position
     */
    int takeChangedFrom() {
        final int from = changedFrom;
        changedFrom = UNCHANGED;
        return from;
    }

    private void touch(final int index) {
        if (index < changedFrom) {
            changedFrom = index;
        }
    }
}
