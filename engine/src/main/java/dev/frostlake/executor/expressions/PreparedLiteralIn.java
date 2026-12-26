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
package dev.frostlake.executor.expressions;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The members of an {@code IN (…)} list of literals, hashed once: whole numbers, or texts. A row's subject of
 * the same kind is looked up in it where each member was compared with it in turn before, which over a list of
 * thousands and a table of many rows was most of a query's time. A list with a NULL, a member that is no literal
 * or members of mixed kinds is not prepared, and a subject of another kind than the list's is compared member by
 * member as before, so every conversion a comparison makes stays where it was.
 */
final class PreparedLiteralIn {

    /**
     * The members a list has to have before it is hashed: any list of more than one. The list is hashed once for the
     * rows an evaluator reads, and each row is then spared a comparison - with what a comparison asks of its two
     * sides' types - for every member.
     */
    static final int WORTH_FROM = 2;

    private final Set<Long> wholeNumbers;
    private final Set<String> texts;

    private PreparedLiteralIn(final Set<Long> wholeNumbers, final Set<String> texts) {
        this.wholeNumbers = wholeNumbers;
        this.texts = texts;
    }

    /**
     * The list's members hashed, where they are all whole numbers or all texts.
     *
     * @param members the members' values, in written order
     * @return the prepared list, or null for a list that is compared member by member
     */
    static PreparedLiteralIn of(final List<Object> members) {
        final Set<Long> wholeNumbers = new HashSet<Long>();
        final Set<String> texts = new HashSet<String>();
        for (final Object member : members) {
            if (isWholeNumber(member)) {
                wholeNumbers.add(Long.valueOf(((Number) member).longValue()));
            } else if (member instanceof String) {
                texts.add((String) member);
            } else {
                return null;
            }
        }
        if (wholeNumbers.isEmpty() == texts.isEmpty()) {
            return null;
        }
        return new PreparedLiteralIn(wholeNumbers.isEmpty() ? null : wholeNumbers, texts.isEmpty() ? null : texts);
    }

    /** Whether the list is one of whole numbers; one of texts otherwise. */
    boolean isOfWholeNumbers() {
        return wholeNumbers != null;
    }

    /**
     * Whether the list holds a subject of the list's own kind.
     *
     * @param subject the row's subject, not null
     * @return whether a member equals it, or null for a subject of another kind, which this cannot say
     */
    Boolean holds(final Object subject) {
        if (wholeNumbers != null) {
            return isWholeNumber(subject)
                ? Boolean.valueOf(wholeNumbers.contains(Long.valueOf(((Number) subject).longValue()))) : null;
        }
        return subject instanceof String ? Boolean.valueOf(texts.contains(subject)) : null;
    }

    private static boolean isWholeNumber(final Object value) {
        return value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte;
    }
}
