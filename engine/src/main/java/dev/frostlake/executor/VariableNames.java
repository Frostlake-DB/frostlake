/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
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

import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The names a statement of a running block reads from the block's variables, {@code IDENTIFIER(:t)}, where they
 * are known as the statement begins. The variable holds, as the statement is judged, what the statement reads as
 * it runs: both happen on the block's own thread with nothing of the block run between them. So the statement
 * reaches what it would reach with each such name written in it, and is judged as that text.
 */
final class VariableNames {

    private VariableNames() {
    }

    /**
     * A DML statement's text with each name it reads from a variable of the running block written out.
     *
     * @param statement the statement
     * @param text      its text
     * @param executor  the executor that runs it
     * @return the text to judge the statement by, or null where the statement reads no such name, is no DML
     *     statement, or reads a name that is not known before it runs
     */
    static String written(final FrostlakeParser.StatementContext statement, final String text,
                          final QueryExecutor executor) {
        if (statement.dmlStatement() == null || !ParallelDmlRequest.namesByVariable(text)
                || executor.getProceduralExecutor() == null || statement.start == null || statement.stop == null
                || text.length() != statement.stop.getStopIndex() - statement.start.getStartIndex() + 1) {
            return null;
        }
        // Each is a place in the text and the name that stands there: first index, last index, name.
        final List<Object[]> names = new ArrayList<Object[]>();
        if (!collect(statement, executor, names) || names.isEmpty()) {
            return null;
        }
        final int origin = statement.start.getStartIndex();
        final StringBuilder written = new StringBuilder();
        int from = 0;
        for (final Object[] name : names) {
            final int first = ((Integer) name[0]).intValue() - origin;
            final int last = ((Integer) name[1]).intValue() - origin;
            if (first < from || last >= text.length()) {
                return null;
            }
            written.append(text, from, first).append((String) name[2]);
            from = last + 1;
        }
        written.append(text, from, text.length());
        final String judged = written.toString();
        // A name read some other way - through a bind, by a call - is still one that is not known.
        return ParallelDmlRequest.namesByVariable(judged) ? null : judged;
    }

    private static boolean collect(final ParseTree tree, final QueryExecutor executor, final List<Object[]> names) {
        for (int i = 0; i < tree.getChildCount(); i++) {
            final ParseTree child = tree.getChild(i);
            if (!(child instanceof FrostlakeParser.IdentifierArgumentContext)) {
                if (!collect(child, executor, names)) {
                    return false;
                }
                continue;
            }
            final FrostlakeParser.IdentifierArgumentContext argument =
                (FrostlakeParser.IdentifierArgumentContext) child;
            if (argument.COLON() == null) {
                // A string names what it holds, as the text is; any other argument is not known.
                continue;
            }
            if (argument.identifier() == null || i < 2 || i + 1 >= tree.getChildCount()
                    || !isToken(tree.getChild(i - 2), FrostlakeParser.KW_IDENTIFIER_REF)
                    || !isToken(tree.getChild(i - 1), FrostlakeLexer.LPAREN)
                    || !isToken(tree.getChild(i + 1), FrostlakeLexer.RPAREN)) {
                return false;
            }
            final String name = held(argument, executor);
            if (name == null) {
                return false;
            }
            final Token first = ((TerminalNode) tree.getChild(i - 2)).getSymbol();
            final Token last = ((TerminalNode) tree.getChild(i + 1)).getSymbol();
            names.add(new Object[] {Integer.valueOf(first.getStartIndex()), Integer.valueOf(last.getStopIndex()),
                name});
        }
        return true;
    }

    private static boolean isToken(final ParseTree node, final int type) {
        return node instanceof TerminalNode && ((TerminalNode) node).getSymbol().getType() == type;
    }

    /** The name a variable of the running block holds, as the statement reads it; null where it holds none. */
    private static String held(final FrostlakeParser.IdentifierArgumentContext argument,
                               final QueryExecutor executor) {
        final ProceduralExecutor block = executor.getProceduralExecutor();
        if (!block.hasVariable(VariableKey.ofWritten(argument.identifier().getText()))) {
            return null;
        }
        try {
            final String name = executor.identifierArgumentText(argument);
            return SqlIdentifiers.isIdentifierReference(name) && !SqlIdentifiers.isIssuedReference(name)
                ? name : null;
        } catch (final RuntimeException unreadable) {
            return null;
        }
    }
}
