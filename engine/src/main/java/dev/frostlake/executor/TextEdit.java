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

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;

/** A change to a statement's text: characters replaced, or written where nothing stood. */
final class TextEdit {

    private final int from;
    private final int to;
    private final String text;
    /** The reference the edit renames where it is a select item's whole value, or null. */
    private final ParseTree item;

    private TextEdit(final int from, final int to, final String text, final ParseTree item) {
        this.from = from;
        this.to = to;
        this.text = text;
        this.item = item;
    }

    /** A node's text replaced. */
    static TextEdit over(final ParserRuleContext node, final String text, final ParseTree item) {
        return new TextEdit(node.getStart().getStartIndex(), node.getStop().getStopIndex(), text, item);
    }

    /** Text written right after a node. */
    static TextEdit after(final ParserRuleContext node, final String text) {
        return new TextEdit(node.getStop().getStopIndex() + 1, node.getStop().getStopIndex(), text, null);
    }

    /** Whether the edit renames a select item's whole value, the one given. */
    boolean of(final ParseTree value) {
        return item != null && item == value;
    }

    int getFrom() {
        return from;
    }

    int getTo() {
        return to;
    }

    String getText() {
        return text;
    }
}
