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
package dev.frostlake.functions.scalar.semistructured;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;

/**
 * An array most of whose elements are made as they are read - the numbers of a range, the holes before an element put
 * far past an array's end - and which holds few of them however long it is.
 */
public final class ComputedArrayNode extends ArrayNode {

    private static final long serialVersionUID = 1L;

    private final transient JsonNodeFactory factory;
    private final transient List<JsonNode> elements;
    private final int held;

    /**
     * An array.
     *
     * @param factory  what makes the nodes added to it
     * @param elements its elements
     * @param held     how many of them it holds
     */
    public ComputedArrayNode(final JsonNodeFactory factory, final List<JsonNode> elements, final int held) {
        super(factory, elements);
        this.factory = factory;
        this.elements = elements;
        this.held = held;
    }

    /** How many elements the array holds rather than makes. */
    public int heldElements() {
        return held;
    }

    /** It is saved as the array it reads as. */
    private Object writeReplace() {
        return new ArrayNode(factory, elements);
    }
}
