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
package dev.frostlake.functions.scalar.string;

import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.expressions.LikeMatcher;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.types.BooleanType;

import java.util.ArrayList;
import java.util.List;

/**
 * The function-call form of a multi-pattern LIKE — LIKE_ALL, LIKE_ANY and ILIKE_ANY are the names the account gives
 * the {@code subject LIKE ALL (…)}, {@code LIKE ANY (…)} and {@code ILIKE ANY (…)} operators, and a call of one
 * takes the subject, the escape and then the patterns: {@code LIKE_ALL('abc', '!', 'a%')} is TRUE, as
 * {@code 'abc' LIKE ALL ('a%') ESCAPE '!'} is. Fewer than three arguments is refused by the count, the call echoed
 * as the operator over its arguments: {@code LIKE_ALL('abc', 'a%')} is "not enough arguments for function
 * ['abc' LIKE_ALL 'a%'], expected 3, got 2". The escape is one character of text or NULL (no escape), anything
 * else being "invalid value ['a%'] for parameter 'escape'"; the patterns answer as the operator's do, a NULL one
 * skipped (live-verified).
 */
public abstract class LikeQuantifiedFunction extends BuiltInFunction {

    private final boolean caseInsensitive;
    private final boolean all;

    /**
     * @param name            the function's name
     * @param caseInsensitive whether it is ILIKE_ANY
     * @param all             whether it is LIKE_ALL
     */
    protected LikeQuantifiedFunction(final String name, final boolean caseInsensitive, final boolean all) {
        super(name, new BooleanType());
        this.caseInsensitive = caseInsensitive;
        this.all = all;
    }

    @Override
    public Object evaluate(final List<Object> args) {
        final Character escape = escapeOf(args.get(1));
        final Object subject = args.get(0);
        if (subject == null) {
            return null;
        }
        final List<String> patterns = new ArrayList<>();
        for (int i = 2; i < args.size(); i++) {
            final Object pattern = args.get(i);
            patterns.add(pattern == null ? null : LikeMatcher.likeText(pattern));
        }
        return LikeMatcher.evaluateLikeAnyAll(LikeMatcher.likeText(subject), patterns, caseInsensitive, all, escape);
    }

    /** The escape character an argument names: none for NULL, else its one character of text. */
    private static Character escapeOf(final Object escape) {
        if (escape == null) {
            return null;
        }
        if (escape instanceof String && ((String) escape).length() == 1) {
            return Character.valueOf(((String) escape).charAt(0));
        }
        final String shown = escape instanceof String ? "'" + escape + "'" : String.valueOf(escape);
        throw new RuntimeException(SqlCompilationError.of("invalid value [" + shown + "] for parameter 'escape'"));
    }

    @Override
    public int getMinArgCount() {
        return 3;
    }

    @Override
    public int getMaxArgCount() {
        return Integer.MAX_VALUE;
    }
}
