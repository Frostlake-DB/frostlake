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

import java.util.Map;

/**
 * About how many bytes of the heap a semi-structured tree takes: its objects, arrays, texts and numbers, the keys left
 * out, which the documents of a shape share. A part shared with other rows counts in full. A long array or object is
 * read by its first members, and a tree of very many members by those reached first, so asking costs little however
 * large the value is.
 */
final class VariantSize {

    /** The members of one array or object that stand for all of them. */
    private static final int SAMPLE = 64;
    /** The members of one tree that are read. */
    private static final int READ_AT_MOST = 4096;
    private static final int CONTAINER_BYTES = 64;
    private static final int REFERENCE_BYTES = 4;
    private static final int NUMBER_BYTES = 40;
    private static final int TEXT_BYTES = 64;

    private int read;

    private VariantSize() {
    }

    /**
     * @param tree the tree
     * @return its bytes, about
     */
    static long of(final JsonNode tree) {
        return new VariantSize().bytesOf(tree);
    }

    private long bytesOf(final JsonNode node) {
        read++;
        if (node.isArray() || node.isObject()) {
            final int size = node.size();
            if (size == 0 || read > READ_AT_MOST) {
                return CONTAINER_BYTES + (long) size * NUMBER_BYTES;
            }
            final int sampled = Math.min(SAMPLE, size);
            long bytes = 0;
            if (node.isArray()) {
                for (int i = 0; i < sampled; i++) {
                    bytes += bytesOf(node.get(i));
                }
            } else {
                int taken = 0;
                for (final Map.Entry<String, JsonNode> member : node.properties()) {
                    if (taken++ == sampled) {
                        break;
                    }
                    bytes += bytesOf(member.getValue());
                }
            }
            return CONTAINER_BYTES + (long) REFERENCE_BYTES * size + (sampled == size ? bytes : bytes / sampled * size);
        }
        if (node.isBoolean() || node.isNull()) {
            return 0;
        }
        return node.isNumber() ? NUMBER_BYTES : TEXT_BYTES + node.asText().length();
    }
}
