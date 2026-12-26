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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The keys of a JSON object in the order they were set, held once for every object that set the same keys in the
 * same order: the rows of one table mostly spell one document, so a million objects of it share one shape and each
 * holds its values alone (see {@link ShapedMembers}).
 *
 * <p>A shape never changes. The shape an object takes when it sets one more key is found from the shape it has,
 * so two objects that set the same keys reach the very same shape. What is shared is bounded. A shape is followed
 * by a few keys at most: an object whose keys are data (an id as a key) stops sharing there and holds its members
 * as a plain map does. And once more first keys or more shapes are known than any document's schema needs, they are
 * all let go and learned again from the objects that come: the objects made before keep the shapes they have.
 */
final class ObjectShape {

    /** The most keys an object of a shape holds; a larger object holds its members as a plain map does. */
    static final int MAX_KEYS = 64;

    /** How many shapes are known at most before they are learned again. */
    static final int MAX_SHAPES = 100_000;
    /** How many different keys may follow one shape. */
    static final int MAX_FOLLOWERS = 16;
    /** How many different keys may open an object before they are learned again. */
    static final int MAX_FIRST_KEYS = 4096;
    /** The most keys read one by one; a longer shape finds a key by its hash. */
    private static final int LINEAR = 8;

    private static final AtomicInteger SHARED = new AtomicInteger();
    private static final ObjectShape EMPTY = new ObjectShape(null, new String[0], true);

    private final ObjectShape parent;
    private final String[] keys;
    /** Where each key stands, by its hash: its position plus one in an open-addressed table; null for a short shape. */
    private final int[] slots;
    /** Whether the shape is one of the shared ones, which alone are followed by others. */
    private final boolean shared;
    /** The shape most objects take next, and the rest of them by the key they set. */
    private volatile ObjectShape next;
    private volatile ConcurrentHashMap<String, ObjectShape> others;
    /** The most keys an object that took this shape went on to hold, as far as seen: what its values are sized for. */
    private int reach;
    /** The shape this one stands for in an object that no longer changes; null for any other shape. */
    private final ObjectShape thawed;
    /** This shape as an object that no longer changes holds it, once one does. */
    private volatile ObjectShape frozen;

    private ObjectShape(final ObjectShape parent, final String[] keys, final boolean shared) {
        this.parent = parent;
        this.keys = keys;
        this.shared = shared;
        this.reach = keys.length;
        this.thawed = null;
        if (keys.length <= LINEAR) {
            this.slots = null;
        } else {
            int capacity = 16;
            while (capacity < keys.length * 2) {
                capacity <<= 1;
            }
            final int[] table = new int[capacity];
            for (int i = 0; i < keys.length; i++) {
                int at = spread(keys[i].hashCode()) & (capacity - 1);
                while (table[at] != 0) {
                    at = (at + 1) & (capacity - 1);
                }
                table[at] = i + 1;
            }
            this.slots = table;
        }
    }

    /** The shape of an object that no longer changes: the keys of {@code thawed}, which nothing follows. */
    private ObjectShape(final ObjectShape thawed) {
        this.parent = null;
        this.keys = thawed.keys;
        this.slots = thawed.slots;
        this.shared = false;
        this.reach = thawed.keys.length;
        this.thawed = thawed;
    }

    /**
     * Whether an object of this shape no longer changes: it is held by more rows than one, and what would change
     * it is refused.
     */
    boolean isFrozen() {
        return thawed != null;
    }

    /**
     * This shape as an object that no longer changes holds it: the same keys, one shape for every such object.
     *
     * @return the shape, which answers {@link #isFrozen()} with true
     */
    ObjectShape frozen() {
        if (thawed != null) {
            return this;
        }
        ObjectShape twin = frozen;
        if (twin == null) {
            synchronized (this) {
                twin = frozen;
                if (twin == null) {
                    twin = new ObjectShape(this);
                    frozen = twin;
                }
            }
        }
        return twin;
    }

    /** The shape the keys were learned as: this shape, or the one it stands for in an object that no longer changes. */
    ObjectShape thawed() {
        return thawed != null ? thawed : this;
    }

    /** The shape of an object that holds nothing. */
    static ObjectShape empty() {
        return EMPTY;
    }

    private static int spread(final int hash) {
        return hash ^ (hash >>> 16);
    }

    /** How many keys the shape holds. */
    int size() {
        return keys.length;
    }

    /** The key at a position. */
    String key(final int index) {
        return keys[index];
    }

    /** Whether this is one of the shapes shared between objects. */
    boolean isShared() {
        return shared;
    }

    /**
     * Where a key stands.
     *
     * @param key the key
     * @return its position, or -1 when the shape does not hold it
     */
    int indexOf(final String key) {
        if (slots == null) {
            for (int i = 0; i < keys.length; i++) {
                final String held = keys[i];
                if (held == key || held.equals(key)) {
                    return i;
                }
            }
            return -1;
        }
        final int mask = slots.length - 1;
        int at = spread(key.hashCode()) & mask;
        int slot = slots[at];
        while (slot != 0) {
            final String held = keys[slot - 1];
            if (held == key || held.equals(key)) {
                return slot - 1;
            }
            at = (at + 1) & mask;
            slot = slots[at];
        }
        return -1;
    }

    /**
     * The shape most objects of this shape take next, where {@code key} is the key they set to take it: the one
     * step of an object that sets its keys in the order the objects before it did, which a document's objects do.
     * A shape is followed only by keys it does not hold, so the key is known to be new without looking for it.
     *
     * @param key a key
     * @return the shape, or null where the key is not the usual next one
     */
    ObjectShape usualWith(final String key) {
        final ObjectShape usual = next;
        if (usual != null) {
            final String last = usual.keys[keys.length];
            if (last == key || last.equals(key)) {
                return usual;
            }
        }
        return null;
    }

    /**
     * The shape of an object of this shape that sets one more key.
     *
     * @param key a key the shape does not hold
     * @return the shape, or null where it is not shared: the object then holds its members as a plain map does
     */
    ObjectShape with(final String key) {
        if (!shared || keys.length >= MAX_KEYS) {
            return null;
        }
        final ObjectShape usual = next;
        if (usual != null && usual.keys[keys.length].equals(key)) {
            return usual;
        }
        final ConcurrentHashMap<String, ObjectShape> rest = others;
        if (rest != null) {
            final ObjectShape found = rest.get(key);
            if (found != null) {
                return found;
            }
        }
        return followedBy(key);
    }

    private synchronized ObjectShape followedBy(final String key) {
        if (next != null && next.keys[keys.length].equals(key)) {
            return next;
        }
        if (others != null) {
            final ObjectShape found = others.get(key);
            if (found != null) {
                return found;
            }
        }
        final int followers = (next == null ? 0 : 1) + (others == null ? 0 : others.size());
        if (parent == null) {
            if (followers >= MAX_FIRST_KEYS || SHARED.get() >= MAX_SHAPES) {
                // More than a schema's worth: the keys are data. What is known is let go, and what the documents
                // really share is learned again from the next of them.
                letGo();
            }
        } else if (followers >= MAX_FOLLOWERS) {
            return null;
        } else if (SHARED.get() >= MAX_SHAPES) {
            // This object holds its members as a plain map does; the ones after it start from an empty table.
            EMPTY.letGo();
            return null;
        }
        SHARED.incrementAndGet();
        final String[] longer = new String[keys.length + 1];
        System.arraycopy(keys, 0, longer, 0, keys.length);
        longer[keys.length] = key;
        final ObjectShape made = new ObjectShape(this, longer, true);
        if (next == null) {
            next = made;
        } else {
            if (others == null) {
                others = new ConcurrentHashMap<>();
            }
            others.put(key, made);
        }
        return made;
    }

    /**
     * Lets go of every shape the engine has learned, as it does by itself once there are too many: for a test that
     * counts shared objects, since a shape some earlier documents gave sixteen followers takes no other.
     */
    static void forgetAll() {
        EMPTY.letGo();
    }

    /** Lets go of every shape that follows this one: of all shapes, as only the empty shape is asked. */
    private synchronized void letGo() {
        next = null;
        others = null;
        SHARED.set(0);
    }

    /**
     * The shape of an object of this shape that drops one key: the shared one where there is one, else a shape of
     * its own, which no other object takes.
     *
     * @param index the position of the key that goes
     * @return the shape, never null
     */
    ObjectShape without(final int index) {
        ObjectShape shape = EMPTY;
        for (int i = 0; i < keys.length && shape != null; i++) {
            if (i != index) {
                shape = shape.with(keys[i]);
            }
        }
        if (shape != null) {
            return shape;
        }
        final String[] shorter = new String[keys.length - 1];
        System.arraycopy(keys, 0, shorter, 0, index);
        System.arraycopy(keys, index + 1, shorter, index, keys.length - index - 1);
        return new ObjectShape(null, shorter, false);
    }

    /**
     * How many values to make room for in an object that has just taken this shape: as many as the objects that
     * took it before went on to hold, so the values of a document's object are sized once.
     *
     * @return the count, at least the shape's own
     */
    int reach() {
        return reach;
    }

    /** Notes that an object of this shape holds {@link #size()} keys, for the shapes it took on the way. */
    void reached() {
        final int held = keys.length;
        for (ObjectShape before = parent; before != null && before.reach < held; before = before.parent) {
            before.reach = held;
        }
    }
}
