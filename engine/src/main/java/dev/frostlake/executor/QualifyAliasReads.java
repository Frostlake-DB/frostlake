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

import dev.frostlake.functions.FunctionRegistry;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Which of a query block's select items its QUALIFY predicate cannot read. The predicate is evaluated for every row
 * of the FROM clause and may name a select item by its alias, so the items are computed for it; an item neither the
 * predicate's words name nor those of an item it reads is not one of them, and is left to the projection, which
 * computes it for the rows the predicate keeps alone. Only an item that answers from its row alone is left out - no
 * subquery, no sequence, no function that draws or reads the session, none a user defined - so that computing it
 * for fewer rows shows nowhere.
 */
final class QualifyAliasReads {

    private QualifyAliasReads() {
    }

    /**
     * The select items a QUALIFY predicate cannot read.
     *
     * @param predicate the predicate
     * @param items     each select item the predicate may name, by its alias in upper case, with its expression
     * @param functions the functions, which tell a built-in that answers from its arguments
     * @return the aliases of the items left to the projection
     */
    static Set<String> unread(final ParseTree predicate, final Map<String, ParserRuleContext> items,
                              final FunctionRegistry functions) {
        final Set<String> words = new HashSet<>();
        collectWords(predicate, words);
        final Set<String> read = new HashSet<>();
        boolean grew = true;
        while (grew) {
            grew = false;
            for (final Map.Entry<String, ParserRuleContext> item : items.entrySet()) {
                // An item may be written over the items before it: what a read item names is read too.
                if (!read.contains(item.getKey()) && words.contains(item.getKey())) {
                    read.add(item.getKey());
                    collectWords(item.getValue(), words);
                    grew = true;
                }
            }
        }
        final Set<String> unread = new HashSet<>();
        for (final Map.Entry<String, ParserRuleContext> item : items.entrySet()) {
            if (!read.contains(item.getKey()) && RepeatableRefreshQuery.answersFromItsRow(item.getValue(), functions)) {
                unread.add(item.getKey());
            }
        }
        return unread;
    }

    /** Every word of an expression as a name would read it: in upper case, a quoted one without its quotes. */
    private static void collectWords(final ParseTree node, final Set<String> words) {
        if (node instanceof TerminalNode) {
            final String text = node.getText();
            words.add(text.toUpperCase(Locale.ROOT));
            if (text.length() > 1 && text.charAt(0) == '"' && text.charAt(text.length() - 1) == '"') {
                words.add(text.substring(1, text.length() - 1).replace("\"\"", "\"").toUpperCase(Locale.ROOT));
            }
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectWords(node.getChild(i), words);
        }
    }
}
