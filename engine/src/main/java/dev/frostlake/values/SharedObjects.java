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
import tools.jackson.databind.node.BigIntegerNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The objects and arrays the documents of many rows hold alike, each held once. The rows of a table mostly spell
 * one document with a few values of their own - an id, a moment - and most of its inner objects are, member for
 * member, the object another row holds: a document that is read to be kept is given the object kept before in
 * place of each such part ({@link #kept}).
 *
 * <p><b>What is shared never changes.</b> An object or array is shared only as a whole - every object, array and
 * value below it is shared or is a plain value - and from the moment it is, it is frozen: what would set, replace
 * or remove a member or an element of it is refused (see {@link ShapedMembers#freeze()},
 * {@link CompactElements#freeze()}). So a function that builds on a document builds a new one, as the engine's do,
 * and one that would write into the document it was given fails rather than change what other rows read.
 *
 * <p><b>What two parts must have alike</b> to be one: the same keys in the same order, and member for member the
 * same shared part or the same plain value of the same kind - a text, a whole number of one width, a decimal with
 * its scale, a boolean, a null. A value of any other kind (a float, a typed or undefined value, an object whose keys
 * no shape holds) is kept by its own row, and so is everything above it. Whatever is read of a row - a path, its
 * text, a comparison, the order of its keys - is therefore what it was.
 *
 * <p><b>Bounds.</b> The parts are found through a table of a fixed number of places, two for each hash: a part
 * that finds both taken takes the place of the one found less often of late, and the part it puts out is kept by
 * the rows that hold it and by them alone. What the table alone may keep alive is bounded in bytes as well: each part is counted with all below it,
 * a part larger than a share of the bound is not shared at all, and once the count passes the bound the table is
 * let go whole and filled again from the documents that come. Nothing waits for it: a place is read and written
 * as one step each, by loaders beside one another and beside any reader of the rows.
 */
public final class SharedObjects {

    /** How many parts the table of the engine finds: two places for each of half as many hashes. */
    static final int PLACES = 1 << 18;
    /** How many bytes the parts in the engine's table may count, each with all below it. */
    static final long MAX_BYTES = 96L << 20;
    /** How deep below a document's top its parts are looked at. */
    private static final int MAX_DEPTH = 64;

    private static final SharedObjects ENGINE = new SharedObjects(PLACES, MAX_BYTES);

    private static volatile boolean sharing =
        !"false".equalsIgnoreCase(System.getProperty("frostlake.values.shareObjects"));

    /**
     * Whether every tree a value is made of is frozen whole as the value is made, shared or not: a check of the
     * engine against itself, switched on by the system property {@code frostlake.values.freezeHeld}. A value's
     * tree is the value's alone from the moment it is wrapped; under the switch anything that still writes into
     * one fails where it writes, which the suite then shows.
     */
    static final boolean FREEZES_HELD = Boolean.getBoolean("frostlake.values.freezeHeld");

    private final int places;
    private final long maxBytes;
    private final long maxPartBytes;
    private volatile SharedObjectsTable table;
    private final AtomicLong found = new AtomicLong();
    private final AtomicLong letGo = new AtomicLong();

    /**
     * @param places   how many parts the table finds, a power of two of at least two
     * @param maxBytes how many bytes its parts may count, each with all below it
     */
    SharedObjects(final int places, final long maxBytes) {
        if (places < 2 || Integer.bitCount(places) != 1) {
            throw new IllegalArgumentException("The places are a power of two of at least two");
        }
        this.places = places;
        this.maxBytes = maxBytes;
        this.maxPartBytes = Math.min(Integer.MAX_VALUE, Math.max(1, maxBytes / 64));
        this.table = new SharedObjectsTable(places);
    }

    /**
     * A document as it is kept: itself, with each of its objects and arrays that a document kept before holds alike
     * replaced by that document's. The tree is the caller's own - just read, seen by nothing else - and is changed
     * in place; where the whole document is one kept before, that one is answered.
     *
     * @param document a tree nothing else holds, or null
     * @return the tree to keep
     */
    public static JsonNode kept(final JsonNode document) {
        return document == null || !sharing ? document : ENGINE.share(document);
    }

    /**
     * Switches the sharing of what documents hold alike on or off for the documents read from now on; the ones
     * read before keep what they hold. It is on unless the system property {@code frostlake.values.shareObjects}
     * is {@code false}.
     *
     * @param on whether documents read from now on share their parts
     * @return whether they did before
     */
    public static boolean sharing(final boolean on) {
        final boolean before = sharing;
        sharing = on;
        return before;
    }

    /**
     * Whether an object or array is one that rows share: frozen, with everything below it.
     *
     * @param node a tree's node
     * @return whether it is shared
     */
    public static boolean isShared(final JsonNode node) {
        return node instanceof ShapedObjectNode ? ((ShapedObjectNode) node).sharedHash() != 0
            : node instanceof CompactArrayNode && ((CompactArrayNode) node).sharedHash() != 0;
    }

    /**
     * Freezes a tree whole, every object and array of it, without sharing any (see {@link #FREEZES_HELD}).
     *
     * @param node a tree, or null
     */
    static void freezeHeld(final JsonNode node) {
        if (node instanceof ShapedObjectNode) {
            final ShapedMembers members = ((ShapedObjectNode) node).members();
            if (members.isFrozen()) {
                return;
            }
            for (final JsonNode held : members.values()) {
                freezeHeld(held);
            }
            members.freeze();
        } else if (node instanceof CompactArrayNode) {
            final CompactElements elements = ((CompactArrayNode) node).heldElements();
            if (elements.isFrozen()) {
                return;
            }
            for (int i = 0; i < elements.size(); i++) {
                freezeHeld(elements.get(i));
            }
            elements.freeze();
        }
    }

    /** How many parts the table holds. */
    int entries() {
        return table.entries();
    }

    /** How many bytes the table's parts count, each with all below it. */
    long bytes() {
        return table.bytes();
    }

    /** How many times a part was found kept before. */
    long found() {
        return found.get();
    }

    /** How many times the table was let go for passing its bound in bytes. */
    long letGo() {
        return letGo.get();
    }

    /** {@link #kept} against this table. */
    JsonNode share(final JsonNode document) {
        return visit(document, 0, new long[1]);
    }

    /**
     * A node as it is kept, each part below it shared where it can be.
     *
     * @param node    the node
     * @param depth   how deep below the document's top it stands
     * @param counted where the bytes of what is visited are added up (see {@link #bytesOf})
     * @return the node to hold in its place
     */
    private JsonNode visit(final JsonNode node, final int depth, final long[] counted) {
        if (node instanceof ShapedObjectNode) {
            return visitObject((ShapedObjectNode) node, depth, counted);
        }
        if (node instanceof CompactArrayNode) {
            return visitArray((CompactArrayNode) node, depth, counted);
        }
        counted[0] += bytesOf(node);
        return node;
    }

    private JsonNode visitObject(final ShapedObjectNode object, final int depth, final long[] counted) {
        final ShapedMembers members = object.members();
        if (object.sharedHash() != 0 || members.isFrozen() || depth > MAX_DEPTH) {
            counted[0] += bytesOf(object);
            return object;
        }
        final ObjectShape shape = members.shape();
        if (shape == null) {
            // Its keys are its own: the object stays with its row, and what it holds is still looked at.
            for (final Map.Entry<String, JsonNode> member : members.entrySet()) {
                final JsonNode held = member.getValue();
                final JsonNode kept = held == null ? null : visit(held, depth + 1, counted);
                if (kept != held) {
                    member.setValue(kept);
                }
            }
            counted[0] += 64;
            return object;
        }
        final long below = counted[0];
        final JsonNode[] values = members.heldValues();
        final int count = shape.size();
        boolean whole = shape.isShared();
        int hash = System.identityHashCode(shape);
        for (int i = 0; i < count; i++) {
            final JsonNode held = values[i];
            final JsonNode kept = held == null ? null : visit(held, depth + 1, counted);
            if (kept != held) {
                values[i] = kept;
            }
            final int part = hashOf(kept);
            whole = whole && part != 0;
            hash = 31 * hash + part;
        }
        counted[0] += 64 + 4L * count;
        if (!whole) {
            return object;
        }
        hash = hash == 0 ? 1 : hash;
        final SharedObjectsTable held = table;
        final int first = held.placeOf(hash);
        for (int place = first; place <= (first | 1); place++) {
            final JsonNode candidate = held.at(place);
            if (candidate instanceof ShapedObjectNode && ((ShapedObjectNode) candidate).sharedHash() == hash
                    && sameMembers((ShapedObjectNode) candidate, shape, values, count)) {
                found.incrementAndGet();
                held.foundAt(place);
                return candidate;
            }
        }
        final long bytes = counted[0] - below;
        if (bytes > maxPartBytes || !members.freeze()) {
            return object;
        }
        object.sharedHash(hash);
        keep(held, first, object, bytes);
        return object;
    }

    private JsonNode visitArray(final CompactArrayNode array, final int depth, final long[] counted) {
        final CompactElements elements = array.heldElements();
        if (array.sharedHash() != 0 || elements.isFrozen() || depth > MAX_DEPTH) {
            counted[0] += bytesOf(array);
            return array;
        }
        final long below = counted[0];
        final int count = elements.size();
        boolean whole = true;
        int hash = 0x41;
        for (int i = 0; i < count; i++) {
            final JsonNode held = elements.get(i);
            final JsonNode kept = held == null ? null : visit(held, depth + 1, counted);
            if (kept != held) {
                elements.set(i, kept);
            }
            final int part = hashOf(kept);
            whole = whole && part != 0;
            hash = 31 * hash + part;
        }
        counted[0] += 72 + 4L * count;
        if (!whole) {
            return array;
        }
        hash = hash == 0 ? 1 : hash;
        final SharedObjectsTable held = table;
        final int first = held.placeOf(hash);
        for (int place = first; place <= (first | 1); place++) {
            final JsonNode candidate = held.at(place);
            if (candidate instanceof CompactArrayNode && ((CompactArrayNode) candidate).sharedHash() == hash
                    && sameElements(((CompactArrayNode) candidate).heldElements(), elements)) {
                found.incrementAndGet();
                held.foundAt(place);
                return candidate;
            }
        }
        final long bytes = counted[0] - below;
        if (bytes > maxPartBytes) {
            return array;
        }
        elements.freeze();
        array.sharedHash(hash);
        keep(held, first, array, bytes);
        return array;
    }

    /**
     * Puts a part where its hash finds it: in the free one of its two places, or in place of the part there that
     * was found less often of late (see {@link SharedObjectsTable#placeFor}).
     */
    private void keep(final SharedObjectsTable held, final int first, final JsonNode part, final long bytes) {
        if (held.put(held.placeFor(first), part, (int) bytes) && held.bytes() > maxBytes && table == held) {
            // More than the table may keep alive by itself: it is let go, and the rows keep what they hold.
            table = new SharedObjectsTable(places);
            letGo.incrementAndGet();
        }
    }

    /**
     * What a member or an element hashes to among the shared parts: a shared object's or array's own hash, a plain
     * value's by its kind and value, and 0 for anything that keeps what holds it from being shared.
     */
    private static int hashOf(final JsonNode node) {
        if (node == null) {
            return 0;
        }
        if (node instanceof ShapedObjectNode) {
            return ((ShapedObjectNode) node).sharedHash();
        }
        if (node instanceof CompactArrayNode) {
            return ((CompactArrayNode) node).sharedHash();
        }
        final Class<?> kind = node.getClass();
        final int hash;
        if (kind == StringNode.class) {
            hash = node.stringValue().hashCode();
        } else if (kind == NullNode.class) {
            hash = 7;
        } else if (kind == BooleanNode.class) {
            hash = node.booleanValue() ? 11 : 13;
        } else if (kind == IntNode.class) {
            hash = 17 + node.intValue();
        } else if (kind == LongNode.class) {
            hash = 19 + Long.hashCode(node.longValue());
        } else if (kind == DecimalNode.class) {
            hash = 23 + node.decimalValue().hashCode();
        } else if (kind == BigIntegerNode.class) {
            hash = 29 + node.bigIntegerValue().hashCode();
        } else {
            return 0;
        }
        return hash == 0 ? 1 : hash;
    }

    /** Whether a member or element is the other's: the same shared part, or the same plain value of one kind. */
    private static boolean same(final JsonNode left, final JsonNode right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        final Class<?> kind = left.getClass();
        if (kind != right.getClass()) {
            return false;
        }
        if (kind == StringNode.class) {
            return left.stringValue().equals(right.stringValue());
        }
        if (kind == IntNode.class) {
            return left.intValue() == right.intValue();
        }
        if (kind == LongNode.class) {
            return left.longValue() == right.longValue();
        }
        if (kind == DecimalNode.class) {
            // A decimal with its scale: 1.0 and 1.00 are two values.
            return left.decimalValue().equals(right.decimalValue());
        }
        if (kind == BigIntegerNode.class) {
            return left.bigIntegerValue().equals(right.bigIntegerValue());
        }
        return false;
    }

    private static boolean sameMembers(final ShapedObjectNode candidate, final ObjectShape shape,
                                       final JsonNode[] values, final int count) {
        final ShapedMembers theirs = candidate.members();
        if (theirs.shape() != shape) {
            return false;
        }
        final JsonNode[] held = theirs.heldValues();
        for (int i = 0; i < count; i++) {
            if (!same(held[i], values[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameElements(final CompactElements theirs, final CompactElements elements) {
        final int count = elements.size();
        if (theirs.size() != count) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            if (!same(theirs.get(i), elements.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * How many bytes a part counts: itself and all below it, a shared part below it in full again, so the count
     * never falls short of what the part keeps alive. It is the same for the same part whenever it is asked.
     */
    static long bytesOf(final JsonNode node) {
        if (node == null) {
            return 0;
        }
        if (node instanceof ShapedObjectNode) {
            final ShapedMembers members = ((ShapedObjectNode) node).members();
            final ObjectShape shape = members.shape();
            if (shape == null) {
                return 64;
            }
            final JsonNode[] values = members.heldValues();
            long bytes = 64 + 4L * shape.size();
            for (int i = 0; i < shape.size(); i++) {
                bytes += bytesOf(values[i]);
            }
            return bytes;
        }
        if (node instanceof CompactArrayNode) {
            final CompactElements elements = ((CompactArrayNode) node).heldElements();
            long bytes = 72 + 4L * elements.size();
            for (int i = 0; i < elements.size(); i++) {
                bytes += bytesOf(elements.get(i));
            }
            return bytes;
        }
        if (node.getClass() == StringNode.class) {
            return 56 + 2L * node.stringValue().length();
        }
        return node instanceof NullNode || node instanceof BooleanNode ? 0 : 48;
    }
}
