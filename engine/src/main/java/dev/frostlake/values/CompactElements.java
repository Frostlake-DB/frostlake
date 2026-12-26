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

package dev.frostlake.values;

import tools.jackson.databind.JsonNode;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.RandomAccess;

/**
 * The elements of a JSON array of a tree that is read to be kept: a plain array of them, grown as elements come,
 * and cut to their number once the array no longer changes. It answers as a list does, and until it is frozen it
 * is changed as one.
 *
 * <p>An array an object shared between rows holds is frozen with the object (see {@link SharedObjects}): what
 * would add, set or remove an element is then refused, since every row that holds the array reads what the others
 * read. Reading keeps nothing in it, so readers beside each other need no care.
 */
final class CompactElements extends AbstractList<JsonNode> implements RandomAccess {

    private static final JsonNode[] NONE = new JsonNode[0];

    private JsonNode[] elements;
    private int size;
    private boolean frozen;

    CompactElements(final int capacity) {
        this.elements = capacity <= 0 ? NONE : new JsonNode[capacity];
    }

    /** Whether the elements no longer change (see {@link #freeze()}). */
    boolean isFrozen() {
        return frozen;
    }

    /** Ends every change of the elements and lets go of the room kept for more of them. */
    void freeze() {
        if (elements.length != size) {
            elements = size == 0 ? NONE : Arrays.copyOf(elements, size);
        }
        frozen = true;
    }

    private void requireChangeable() {
        if (frozen) {
            throw new IllegalStateException(
                "An array that rows share is read alone: a change is made in a copy of it");
        }
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public JsonNode get(final int index) {
        if (index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for length " + size);
        }
        return elements[index];
    }

    @Override
    public JsonNode set(final int index, final JsonNode element) {
        requireChangeable();
        final JsonNode before = get(index);
        elements[index] = element;
        return before;
    }

    @Override
    public boolean add(final JsonNode element) {
        requireChangeable();
        if (size == elements.length) {
            elements = Arrays.copyOf(elements, size < 4 ? size + 1 : size + (size >> 1));
        }
        elements[size++] = element;
        modCount++;
        return true;
    }

    @Override
    public void add(final int index, final JsonNode element) {
        requireChangeable();
        if (index < 0 || index > size) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for length " + size);
        }
        if (size == elements.length) {
            elements = Arrays.copyOf(elements, size < 4 ? size + 1 : size + (size >> 1));
        }
        System.arraycopy(elements, index, elements, index + 1, size - index);
        elements[index] = element;
        size++;
        modCount++;
    }

    @Override
    public boolean addAll(final Collection<? extends JsonNode> added) {
        requireChangeable();
        final Object[] coming = added.toArray();
        if (coming.length == 0) {
            return false;
        }
        if (size + coming.length > elements.length) {
            elements = Arrays.copyOf(elements, size + coming.length);
        }
        for (final Object element : coming) {
            elements[size++] = (JsonNode) element;
        }
        modCount++;
        return true;
    }

    @Override
    public JsonNode remove(final int index) {
        requireChangeable();
        final JsonNode before = get(index);
        System.arraycopy(elements, index + 1, elements, index, size - index - 1);
        elements[--size] = null;
        modCount++;
        return before;
    }

    @Override
    public void clear() {
        requireChangeable();
        Arrays.fill(elements, 0, size, null);
        size = 0;
        modCount++;
    }

    @Override
    public Iterator<JsonNode> iterator() {
        if (!frozen) {
            return super.iterator();
        }
        // Nothing changes under it: the elements are read as they stand, and none is removed through it.
        return new Iterator<JsonNode>() {
            private int at;

            @Override
            public boolean hasNext() {
                return at < size;
            }

            @Override
            public JsonNode next() {
                if (at >= size) {
                    throw new NoSuchElementException();
                }
                return elements[at++];
            }

            @Override
            public void remove() {
                requireChangeable();
            }
        };
    }

    @Override
    public Object[] toArray() {
        return Arrays.copyOf(elements, size, Object[].class);
    }

    /** As a list answers: the same elements in the same order, whatever holds them. */
    @Override
    public boolean equals(final Object other) {
        if (other == this) {
            return true;
        }
        if (other instanceof CompactElements) {
            final CompactElements that = (CompactElements) other;
            if (that.size != size) {
                return false;
            }
            for (int i = 0; i < size; i++) {
                final JsonNode mine = elements[i];
                final JsonNode theirs = that.elements[i];
                if (mine != theirs && (mine == null || !mine.equals(theirs))) {
                    return false;
                }
            }
            return true;
        }
        if (!(other instanceof List)) {
            return false;
        }
        final List<?> that = (List<?>) other;
        if (that.size() != size) {
            return false;
        }
        int at = 0;
        for (final Object theirs : that) {
            final JsonNode mine = at < size ? elements[at] : null;
            if (at >= size || (mine == null ? theirs != null : !mine.equals(theirs))) {
                return false;
            }
            at++;
        }
        return at == size;
    }

    /** As a list answers. */
    @Override
    public int hashCode() {
        int hash = 1;
        for (int i = 0; i < size; i++) {
            hash = 31 * hash + (elements[i] == null ? 0 : elements[i].hashCode());
        }
        return hash;
    }
}
