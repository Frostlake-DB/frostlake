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
package dev.frostlake.executor;

import dev.frostlake.parser.FrostlakeParser;

import java.util.List;

import org.antlr.v4.runtime.ParserRuleContext;

/**
 * The tuples of a FROM item's VALUES list, whichever way the item writes it: in parentheses,
 * {@code (VALUES (1), (2)) v}, or bare, {@code VALUES (1), (2)}. The two are rules of their own in the grammar -
 * a bare list may be followed by a comma and the next FROM item, which no other tuple list may - and read alike.
 */
public final class ValueTuples {

    private ValueTuples() {
    }

    /**
     * The tuple list a FROM item writes.
     *
     * @param source the FROM item
     * @return the list's tree, or null where the item is no VALUES list
     */
    public static ParserRuleContext listOf(final FrostlakeParser.TableSourceContext source) {
        return source.valueTupleList() != null ? source.valueTupleList() : source.bareValueTupleList();
    }

    /**
     * The tuples a FROM item's VALUES list writes.
     *
     * @param source the FROM item
     * @return the tuples in written order, or null where the item is no VALUES list
     */
    public static List<FrostlakeParser.ValueTupleContext> of(final FrostlakeParser.TableSourceContext source) {
        return of(listOf(source));
    }

    /**
     * The tuples of a tuple list of either rule.
     *
     * @param list the list's tree, or null
     * @return the tuples in written order, or null for no list
     */
    public static List<FrostlakeParser.ValueTupleContext> of(final ParserRuleContext list) {
        if (list instanceof FrostlakeParser.ValueTupleListContext) {
            return ((FrostlakeParser.ValueTupleListContext) list).valueTuple();
        }
        if (list instanceof FrostlakeParser.BareValueTupleListContext) {
            return ((FrostlakeParser.BareValueTupleListContext) list).valueTuple();
        }
        return null;
    }
}
