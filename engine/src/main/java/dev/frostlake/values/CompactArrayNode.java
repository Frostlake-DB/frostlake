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

import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * A JSON array of a tree that is read to be kept: it holds its elements as {@link CompactElements} do, exactly as
 * many as it has once it no longer changes, and refuses a change from then on. It is an array node in every other
 * way.
 */
final class CompactArrayNode extends ArrayNode {

    private static final long serialVersionUID = 1L;

    private final transient CompactElements held;
    /** What the array hashes to among the objects and arrays rows share, once it is one of them; else 0. */
    private transient int sharedHash;

    CompactArrayNode(final JsonNodeFactory factory, final int capacity) {
        this(factory, new CompactElements(capacity));
    }

    private CompactArrayNode(final JsonNodeFactory factory, final CompactElements elements) {
        super(factory, elements);
        this.held = elements;
    }

    /** The array's elements. */
    CompactElements heldElements() {
        return held;
    }

    int sharedHash() {
        return sharedHash;
    }

    void sharedHash(final int hash) {
        this.sharedHash = hash;
    }
}
