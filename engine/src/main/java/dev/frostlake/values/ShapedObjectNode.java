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

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A JSON object that holds its members as {@link ShapedMembers} do: its keys by a shape shared with the objects of
 * the same keys, its values alone its own. It is an object node in every other way.
 */
final class ShapedObjectNode extends ObjectNode {

    private static final long serialVersionUID = 1L;

    /** What the object hashes to among the objects rows share, once it is one of them; else 0. */
    private transient int sharedHash;

    ShapedObjectNode(final JsonNodeFactory factory) {
        super(factory, new ShapedMembers());
    }

    /** The object's members. */
    ShapedMembers members() {
        return (ShapedMembers) _children;
    }

    int sharedHash() {
        return sharedHash;
    }

    void sharedHash(final int hash) {
        this.sharedHash = hash;
    }

    /** The shape that holds the object's keys, or null where its members are held as a plain map holds them. */
    ObjectShape shape() {
        return ((ShapedMembers) _children).shape();
    }
}
