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

import java.util.AbstractCollection;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * The members of a JSON object, in the order they were set, as a map that holds little: the keys are the object's
 * {@link ObjectShape}, shared with every object that set the same keys in the same order, and the object itself
 * holds its values alone, one reference each. A plain linked map holds an entry, a slot and the map's own
 * bookkeeping for each member, several times the member's own size in a document of many small values.
 *
 * <p>It answers as a linked map does: the keys keep the order they were set in, setting a key again keeps its
 * place, and its views write through. An object of more keys than a shape holds, or of keys no shape is shared
 * for, holds its members in a plain linked map instead, as it does once it is given a null key.
 *
 * <p>Like the map it stands for it is not safe to change beside a reader; a tree that is shared is never changed,
 * and reading keeps nothing in it, so readers beside each other need no care.
 */
final class ShapedMembers implements Map<String, JsonNode> {

    private static final JsonNode[] NONE = new JsonNode[0];

    private ObjectShape shape = ObjectShape.empty();
    private JsonNode[] values = NONE;
    /** The members where no shape holds their keys, and then all of them; else null. */
    private LinkedHashMap<String, JsonNode> plain;

    /** The shape that holds the keys, as the keys were learned, or null where a plain map holds the members. */
    ObjectShape shape() {
        return plain == null ? shape.thawed() : null;
    }

    /** The values in the order of the shape's keys; the first {@link #size()} of them are the members'. */
    JsonNode[] heldValues() {
        return values;
    }

    /** Whether the members no longer change (see {@link #freeze()}). */
    boolean isFrozen() {
        return shape.isFrozen();
    }

    /**
     * Ends every change of the members: the object is about to be held by more rows than one, each of which reads
     * what the others read. From now on what would set, replace or remove a member is refused; reading is as it
     * was. Members a plain map holds are not frozen, and such an object is never shared.
     *
     * @return whether the members are frozen now
     */
    boolean freeze() {
        if (plain != null) {
            return false;
        }
        if (values.length != shape.size()) {
            values = Arrays.copyOf(values, shape.size());
        }
        shape = shape.frozen();
        return true;
    }

    /** Refuses a change of members that no longer change. */
    private void requireChangeable() {
        if (shape.isFrozen()) {
            throw new IllegalStateException(
                "An object that rows share is read alone: a change is made in a copy of it");
        }
    }

    @Override
    public int size() {
        return plain != null ? plain.size() : shape.size();
    }

    @Override
    public boolean isEmpty() {
        return size() == 0;
    }

    @Override
    public boolean containsKey(final Object key) {
        if (plain != null) {
            return plain.containsKey(key);
        }
        return key instanceof String && shape.indexOf((String) key) >= 0;
    }

    @Override
    public boolean containsValue(final Object value) {
        if (plain != null) {
            return plain.containsValue(value);
        }
        for (int i = 0; i < shape.size(); i++) {
            if (value == null ? values[i] == null : value.equals(values[i])) {
                return true;
            }
        }
        return false;
    }

    @Override
    public JsonNode get(final Object key) {
        if (plain != null) {
            return plain.get(key);
        }
        if (!(key instanceof String)) {
            return null;
        }
        final int index = shape.indexOf((String) key);
        return index < 0 ? null : values[index];
    }

    @Override
    public JsonNode put(final String key, final JsonNode value) {
        requireChangeable();
        if (plain != null) {
            return plain.put(key, value);
        }
        if (key == null) {
            return unshaped().put(key, value);
        }
        ObjectShape longer = shape.usualWith(key);
        if (longer == null) {
            final int index = shape.indexOf(key);
            if (index >= 0) {
                final JsonNode before = values[index];
                values[index] = value;
                return before;
            }
            longer = shape.with(key);
            if (longer == null) {
                return unshaped().put(key, value);
            }
        }
        final int held = shape.size();
        if (values.length <= held) {
            // Room for two, then for what objects of this shape went on to hold: by its third key an object has
            // mostly told which of the documents' objects it is, and one that stops before holds nothing unused.
            values = Arrays.copyOf(values, held < 2 ? Math.min(Math.max(longer.reach(), held + 1), 2)
                : Math.max(longer.reach(), held + 1));
        }
        values[held] = value;
        shape = longer;
        longer.reached();
        return null;
    }

    /** Hands the members to a plain linked map, which holds them from now on. */
    private LinkedHashMap<String, JsonNode> unshaped() {
        final LinkedHashMap<String, JsonNode> members = new LinkedHashMap<>();
        for (int i = 0; i < shape.size(); i++) {
            members.put(shape.key(i), values[i]);
        }
        plain = members;
        shape = ObjectShape.empty();
        values = NONE;
        return members;
    }

    @Override
    public JsonNode remove(final Object key) {
        requireChangeable();
        if (plain != null) {
            return plain.remove(key);
        }
        if (!(key instanceof String)) {
            return null;
        }
        final int index = shape.indexOf((String) key);
        return index < 0 ? null : removeAt(index);
    }

    private JsonNode removeAt(final int index) {
        requireChangeable();
        final JsonNode before = values[index];
        final int held = shape.size();
        final ObjectShape shorter = shape.without(index);
        System.arraycopy(values, index + 1, values, index, held - index - 1);
        values[held - 1] = null;
        shape = shorter;
        return before;
    }

    @Override
    public void putAll(final Map<? extends String, ? extends JsonNode> members) {
        requireChangeable();
        for (final Map.Entry<? extends String, ? extends JsonNode> member : members.entrySet()) {
            put(member.getKey(), member.getValue());
        }
    }

    @Override
    public void clear() {
        requireChangeable();
        plain = null;
        shape = ObjectShape.empty();
        values = NONE;
    }

    /** Refuses a view's step once the keys changed under it, other than by the view's own removal. */
    private void requireShape(final ObjectShape expected) {
        if (plain != null || shape != expected) {
            throw new ConcurrentModificationException();
        }
    }

    @Override
    public Set<String> keySet() {
        if (plain != null) {
            return plain.keySet();
        }
        return new AbstractSet<String>() {
            @Override
            public Iterator<String> iterator() {
                if (plain != null) {
                    return plain.keySet().iterator();
                }
                return new Iterator<String>() {
                    private ObjectShape expected = shape;
                    private int at;
                    private boolean removable;

                    @Override
                    public boolean hasNext() {
                        return at < expected.size();
                    }

                    @Override
                    public String next() {
                        requireShape(expected);
                        if (at >= expected.size()) {
                            throw new NoSuchElementException();
                        }
                        removable = true;
                        return expected.key(at++);
                    }

                    @Override
                    public void remove() {
                        if (!removable) {
                            throw new IllegalStateException();
                        }
                        requireShape(expected);
                        removeAt(--at);
                        expected = shape;
                        removable = false;
                    }
                };
            }

            @Override
            public int size() {
                return ShapedMembers.this.size();
            }

            @Override
            public boolean contains(final Object key) {
                return containsKey(key);
            }

            @Override
            public boolean remove(final Object key) {
                final boolean held = containsKey(key);
                ShapedMembers.this.remove(key);
                return held;
            }

            @Override
            public void clear() {
                ShapedMembers.this.clear();
            }
        };
    }

    @Override
    public Collection<JsonNode> values() {
        if (plain != null) {
            return plain.values();
        }
        return new AbstractCollection<JsonNode>() {
            @Override
            public Iterator<JsonNode> iterator() {
                if (plain != null) {
                    return plain.values().iterator();
                }
                return new Iterator<JsonNode>() {
                    private ObjectShape expected = shape;
                    private int at;
                    private boolean removable;

                    @Override
                    public boolean hasNext() {
                        return at < expected.size();
                    }

                    @Override
                    public JsonNode next() {
                        requireShape(expected);
                        if (at >= expected.size()) {
                            throw new NoSuchElementException();
                        }
                        removable = true;
                        return values[at++];
                    }

                    @Override
                    public void remove() {
                        if (!removable) {
                            throw new IllegalStateException();
                        }
                        requireShape(expected);
                        removeAt(--at);
                        expected = shape;
                        removable = false;
                    }
                };
            }

            @Override
            public int size() {
                return ShapedMembers.this.size();
            }

            @Override
            public void clear() {
                ShapedMembers.this.clear();
            }
        };
    }

    @Override
    public Set<Map.Entry<String, JsonNode>> entrySet() {
        if (plain != null) {
            return plain.entrySet();
        }
        return new AbstractSet<Map.Entry<String, JsonNode>>() {
            @Override
            public Iterator<Map.Entry<String, JsonNode>> iterator() {
                if (plain != null) {
                    return plain.entrySet().iterator();
                }
                return new Iterator<Map.Entry<String, JsonNode>>() {
                    private ObjectShape expected = shape;
                    private int at;
                    private boolean removable;

                    @Override
                    public boolean hasNext() {
                        return at < expected.size();
                    }

                    @Override
                    public Map.Entry<String, JsonNode> next() {
                        requireShape(expected);
                        if (at >= expected.size()) {
                            throw new NoSuchElementException();
                        }
                        removable = true;
                        final int index = at++;
                        return member(expected.key(index), values[index]);
                    }

                    @Override
                    public void remove() {
                        if (!removable) {
                            throw new IllegalStateException();
                        }
                        requireShape(expected);
                        removeAt(--at);
                        expected = shape;
                        removable = false;
                    }
                };
            }

            @Override
            public int size() {
                return ShapedMembers.this.size();
            }

            @Override
            public boolean contains(final Object entry) {
                if (!(entry instanceof Map.Entry)) {
                    return false;
                }
                final Map.Entry<?, ?> member = (Map.Entry<?, ?>) entry;
                if (!containsKey(member.getKey())) {
                    return false;
                }
                final JsonNode held = get(member.getKey());
                return held == null ? member.getValue() == null : held.equals(member.getValue());
            }

            @Override
            public void clear() {
                ShapedMembers.this.clear();
            }
        };
    }

    /** One member as a view's entry: setting its value sets the member's. */
    private Map.Entry<String, JsonNode> member(final String key, final JsonNode held) {
        return new Map.Entry<String, JsonNode>() {
            private JsonNode value = held;

            @Override
            public String getKey() {
                return key;
            }

            @Override
            public JsonNode getValue() {
                return value;
            }

            @Override
            public JsonNode setValue(final JsonNode replacement) {
                final JsonNode before = value;
                put(key, replacement);
                value = replacement;
                return before;
            }

            @Override
            public boolean equals(final Object other) {
                if (!(other instanceof Map.Entry)) {
                    return false;
                }
                final Map.Entry<?, ?> that = (Map.Entry<?, ?>) other;
                return key.equals(that.getKey())
                    && (value == null ? that.getValue() == null : value.equals(that.getValue()));
            }

            @Override
            public int hashCode() {
                return key.hashCode() ^ (value == null ? 0 : value.hashCode());
            }

            @Override
            public String toString() {
                return key + "=" + value;
            }
        };
    }

    /** As a map answers: the same keys with equal values, whatever the order and whatever holds them. */
    @Override
    public boolean equals(final Object other) {
        if (other == this) {
            return true;
        }
        if (!(other instanceof Map)) {
            return false;
        }
        if (plain != null) {
            return plain.equals(other);
        }
        final Map<?, ?> that = (Map<?, ?>) other;
        final int held = shape.size();
        if (that.size() != held) {
            return false;
        }
        if (that instanceof ShapedMembers && ((ShapedMembers) that).shape() == shape.thawed()) {
            final JsonNode[] theirs = ((ShapedMembers) that).values;
            for (int i = 0; i < held; i++) {
                if (values[i] != theirs[i] && (values[i] == null || !values[i].equals(theirs[i]))) {
                    return false;
                }
            }
            return true;
        }
        for (int i = 0; i < held; i++) {
            final Object theirs = that.get(shape.key(i));
            if (values[i] == null ? theirs != null || !that.containsKey(shape.key(i)) : !values[i].equals(theirs)) {
                return false;
            }
        }
        return true;
    }

    /** As a map answers: the sum of its entries' hashes. */
    @Override
    public int hashCode() {
        if (plain != null) {
            return plain.hashCode();
        }
        int hash = 0;
        for (int i = 0; i < shape.size(); i++) {
            hash += shape.key(i).hashCode() ^ (values[i] == null ? 0 : values[i].hashCode());
        }
        return hash;
    }

    @Override
    public String toString() {
        if (plain != null) {
            return plain.toString();
        }
        final StringBuilder text = new StringBuilder("{");
        for (int i = 0; i < shape.size(); i++) {
            text.append(i > 0 ? ", " : "").append(shape.key(i)).append('=').append(values[i]);
        }
        return text.append('}').toString();
    }
}
