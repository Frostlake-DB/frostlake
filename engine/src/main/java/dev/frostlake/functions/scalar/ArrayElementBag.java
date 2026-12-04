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
package dev.frostlake.functions.scalar;

import dev.frostlake.values.VariantOrder;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A multiset of array elements matched the way ARRAY_DISTINCT, ARRAY_INTERSECTION and ARRAY_EXCEPT match
 * them: two elements match when {@link VariantOrder#compare} answers zero, so a DOUBLE matches an exact
 * number that converts to it ({@code 12345678901234567890} matches {@code 12345678901234567890::DOUBLE}, and
 * so does every integer that rounds to the same double), {@code [1]} matches {@code [1.0]} and objects match
 * whatever their key order, while two exact numbers match only when equal. That match is not transitive, so
 * the bag keeps every element and answers by comparing within the bucket of {@link VariantOrder#approximateKey}.
 */
public final class ArrayElementBag {

    private final Map<String, List<JsonNode>> buckets = new HashMap<>();

    /**
     * Adds an element.
     *
     * @param element the element
     */
    public void add(final JsonNode element) {
        final String key = VariantOrder.approximateKey(element);
        List<JsonNode> bucket = buckets.get(key);
        if (bucket == null) {
            bucket = new ArrayList<>();
            buckets.put(key, bucket);
        }
        bucket.add(element);
    }

    /**
     * Whether an element the bag holds matches this one.
     *
     * @param element the element
     * @return true when one matches
     */
    public boolean contains(final JsonNode element) {
        return indexOf(buckets.get(VariantOrder.approximateKey(element)), element) >= 0;
    }

    /**
     * Removes the earliest-added element that matches this one.
     *
     * @param element the element
     * @return true when one matched and was removed
     */
    public boolean remove(final JsonNode element) {
        final List<JsonNode> bucket = buckets.get(VariantOrder.approximateKey(element));
        final int index = indexOf(bucket, element);
        if (index < 0) {
            return false;
        }
        bucket.remove(index);
        return true;
    }

    private static int indexOf(final List<JsonNode> bucket, final JsonNode element) {
        if (bucket == null) {
            return -1;
        }
        for (int i = 0; i < bucket.size(); i++) {
            if (VariantOrder.compare(bucket.get(i), element) == 0) {
                return i;
            }
        }
        return -1;
    }
}
