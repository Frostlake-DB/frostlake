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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * Makes the nodes of a tree that is read to be kept - a staged file's record, a document PARSE_JSON reads, a stored
 * value read back from its text - so that a table of them holds little: an object holds its members as
 * {@link ShapedMembers} do, its keys shared with every object of the same keys, and a short string that was read a
 * moment ago is the node read then rather than a second one, as the same few words fill one member of every row.
 *
 * <p>A tree it makes reads, compares and prints as any other; an object made from one of its objects (a copy, a
 * member object put into it) is made here too.
 */
public final class CompactNodes extends JsonNodeFactory {

    private static final long serialVersionUID = 1L;

    private static final CompactNodes FACTORY = new CompactNodes();

    /** The longest string that is looked up among the ones read before: an id, a time, a word. */
    private static final int MAX_SHARED_LENGTH = 40;

    /**
     * The strings read last, each where its hash puts it; one read again is found there unless another took its
     * place. A node never changes, so the ones found are safe to hold in any number of trees, and a place read
     * while another thread writes it holds one whole node or the other.
     */
    private static final StringNode[] RECENT = new StringNode[1 << 14];

    private CompactNodes() {
    }

    /** The factory, which a mapper that reads trees to be kept is built with. */
    public static CompactNodes factory() {
        return FACTORY;
    }

    @Override
    public ObjectNode objectNode() {
        return new ShapedObjectNode(this);
    }

    @Override
    public ArrayNode arrayNode() {
        return new CompactArrayNode(this, 0);
    }

    @Override
    public ArrayNode arrayNode(final int capacity) {
        return new CompactArrayNode(this, capacity);
    }

    @Override
    public StringNode stringNode(final String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_SHARED_LENGTH) {
            return super.stringNode(text);
        }
        final int hash = text.hashCode();
        final int at = (hash ^ (hash >>> 14)) & (RECENT.length - 1);
        final StringNode recent = RECENT[at];
        if (recent != null && recent.stringValue().equals(text)) {
            return recent;
        }
        final StringNode made = super.stringNode(text);
        RECENT[at] = made;
        return made;
    }

    /**
     * Whether an object of a tree holds its members by a shape shared with the objects of the same keys.
     *
     * @param object a tree's node
     * @return whether it is an object made here whose keys a shape holds
     */
    public static boolean isShaped(final JsonNode object) {
        return shapeOf(object) != null;
    }

    /**
     * Whether two objects hold their keys by the very same shape: one array of keys for both.
     *
     * @param left  an object
     * @param right another
     * @return whether both are made here and share their keys
     */
    public static boolean shareKeys(final JsonNode left, final JsonNode right) {
        final ObjectShape shape = shapeOf(left);
        return shape != null && shape.isShared() && shape == shapeOf(right);
    }

    private static ObjectShape shapeOf(final JsonNode object) {
        return object instanceof ShapedObjectNode ? ((ShapedObjectNode) object).shape() : null;
    }
}
