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

import dev.frostlake.functions.scalar.hash.HashCanonicalValue;
import dev.frostlake.values.DecfloatTextNode;
import dev.frostlake.values.VariantOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Whether two arrays share a member, as ARRAYS_OVERLAP finds it. Members meet where they are the same value, read
 * exactly. An exact number meets a DOUBLE where the two hash alike: {@code [2]} meets {@code [2::DOUBLE]} and
 * {@code [1.234567890123456789]} its own DOUBLE, while {@code [9007199254740993]} and {@code [123456789012345.67]} do
 * not meet theirs, which {@code =} finds equal. A whole number also meets the DOUBLE whose seventeen significant
 * digits spell it: {@code [12345678901234567000]} meets the 12345678901234567168 it rounds to (live-verified).
 */
final class ArrayMemberMeeting {

    private static final MathContext SEVENTEEN_DIGITS = new MathContext(17, RoundingMode.HALF_EVEN);

    private ArrayMemberMeeting() {
    }

    /**
     * Whether some member of one array meets some member of another.
     *
     * @param one   the first array
     * @param other the second array
     * @return true where a pair meets
     */
    static boolean anyMeets(final ArrayNode one, final ArrayNode other) {
        final Set<String> exact = new HashSet<>();
        boolean inexact = false;
        for (final JsonNode member : one) {
            if (holdsDouble(member)) {
                inexact = true;
            } else {
                exact.add(VariantOrder.comparisonKey(member));
            }
        }
        for (final JsonNode member : other) {
            if (holdsDouble(member)) {
                inexact = true;
            } else if (exact.contains(VariantOrder.comparisonKey(member))) {
                return true;
            }
        }
        return inexact && anyPairMeets(one, other);
    }

    /** As {@link #anyMeets} where a DOUBLE is among the members: only pairs equal as doubles are looked at. */
    private static boolean anyPairMeets(final ArrayNode one, final ArrayNode other) {
        final Map<String, List<JsonNode>> buckets = new HashMap<>();
        for (final JsonNode member : one) {
            final String key = VariantOrder.approximateKey(member);
            List<JsonNode> bucket = buckets.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>();
                buckets.put(key, bucket);
            }
            bucket.add(member);
        }
        for (final JsonNode member : other) {
            final List<JsonNode> bucket = buckets.get(VariantOrder.approximateKey(member));
            if (bucket == null) {
                continue;
            }
            for (final JsonNode candidate : bucket) {
                if (meets(candidate, member)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether two members equal as doubles meet; of two containers, each pair of members has to. */
    private static boolean meets(final JsonNode one, final JsonNode other) {
        if (one.isContainer() && other.isContainer()) {
            if (one.isArray()) {
                for (int i = 0; i < one.size(); i++) {
                    if (!meets(one.get(i), other.get(i))) {
                        return false;
                    }
                }
                return true;
            }
            for (final Map.Entry<String, JsonNode> member : one.properties()) {
                if (!meets(member.getValue(), other.get(member.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        final boolean first = isDouble(one);
        if (first == isDouble(other) || !one.isNumber() || !other.isNumber()) {
            return VariantOrder.comparisonKey(one).equals(VariantOrder.comparisonKey(other));
        }
        return meetsDouble((first ? other : one).decimalValue(), (first ? one : other).doubleValue());
    }

    private static boolean meetsDouble(final BigDecimal exact, final double inexact) {
        if (Double.isNaN(inexact) || Double.isInfinite(inexact)) {
            return false;
        }
        if (HashCanonicalValue.hashAlike(exact, Double.valueOf(inexact))) {
            return true;
        }
        return exact.stripTrailingZeros().scale() <= 0
            && exact.compareTo(new BigDecimal(inexact).round(SEVENTEEN_DIGITS)) == 0;
    }

    private static boolean isDouble(final JsonNode node) {
        return (node.isDouble() || node.isFloat()) && !DecfloatTextNode.holds(node);
    }

    private static boolean holdsDouble(final JsonNode node) {
        if (isDouble(node)) {
            return true;
        }
        if (node.isContainer()) {
            for (final JsonNode member : node) {
                if (holdsDouble(member)) {
                    return true;
                }
            }
        }
        return false;
    }
}
