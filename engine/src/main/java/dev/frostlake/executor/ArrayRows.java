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

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

/**
 * A list of a fixed length over an array of its own, for the lists a dynamic table's refreshes keep one element a row
 * in: a refresh by change copies what stays between two changes of the list before it as one block of references,
 * without asking for an element.
 *
 * @param <T> what the list holds
 */
final class ArrayRows<T> extends AbstractList<T> implements RandomAccess {

    private final Object[] held;

    private ArrayRows(final Object[] held) {
        this.held = held;
    }

    /**
     * The list that is left of another when elements go and others come.
     *
     * @param before  the other list
     * @param removed the places of the elements that go, in it and rising
     * @param addedAt the places of the elements that come, in the new list and rising
     * @param added   the elements that come, in the order of their places
     * @param <T>     what the lists hold
     * @return the new list
     */
    static <T> ArrayRows<T> changed(final List<T> before, final int[] removed, final int[] addedAt,
                                    final List<? extends T> added) {
        final Object[] now = new Object[before.size() - removed.length + addedAt.length];
        final KeptRuns kept = new KeptRuns(before.size(), removed, addedAt);
        while (kept.next()) {
            copy(before, kept.from(), now, kept.to(), kept.length());
        }
        for (int a = 0; a < addedAt.length; a++) {
            now[addedAt[a]] = added.get(a);
        }
        return new ArrayRows<T>(now);
    }

    private static void copy(final List<?> from, final int at, final Object[] into, final int to, final int length) {
        if (from instanceof ArrayRows) {
            System.arraycopy(((ArrayRows<?>) from).held, at, into, to, length);
        } else if (length == 1) {
            into[to] = from.get(at);
        } else {
            System.arraycopy(from.subList(at, at + length).toArray(), 0, into, to, length);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public T get(final int index) {
        return (T) held[index];
    }

    @Override
    @SuppressWarnings("unchecked")
    public T set(final int index, final T element) {
        final T was = (T) held[index];
        held[index] = element;
        return was;
    }

    @Override
    public int size() {
        return held.length;
    }

    @Override
    public Object[] toArray() {
        return Arrays.copyOf(held, held.length);
    }
}
