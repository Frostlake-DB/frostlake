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

import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * The statements running on a thread, the innermost last, and which of them hold rows they have read: a statement
 * that changes anything, and a query that reads a relation, goes on over what it read, so the engine may not be
 * given up in the middle of it - another session's committed change to those rows would be overwritten by what the
 * statement computed from them, or the statement would go on over storage that changed shape. A wait gives the
 * engine up only where no such statement runs (see {@link SystemWait}): in a query that reads no relation, a CALL,
 * and between the statements of a block or a procedure, whose statements are judged each for itself. A block's own
 * expression - a condition's, a value's - holds rows where it reads a query. A statement that only reads sleeps the
 * waits reached inside it once it has ended and holds no row any more (see {@link DeferredWaits}).
 */
public final class StatementsHoldingRows {

    private static final String WAIT = "SYSTEM$WAIT";

    private static final ThreadLocal<Deque<FrostlakeParser.StatementContext>> RUNNING =
        new ThreadLocal<Deque<FrostlakeParser.StatementContext>>() {
            @Override
            protected Deque<FrostlakeParser.StatementContext> initialValue() {
                return new ArrayDeque<FrostlakeParser.StatementContext>();
            }
        };

    /** How deep the thread is in a block's own expressions that read a query. */
    private static final ThreadLocal<int[]> READING = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };

    private StatementsHoldingRows() {
    }

    /**
     * A block's own expression that reads a query begins to be evaluated: it goes on over what the query read as a
     * query goes on over its rows, so a wait in it holds the engine.
     */
    static void enterReading() {
        READING.get()[0]++;
    }

    /** The expression {@link #enterReading} began has its value. */
    static void leaveReading() {
        READING.get()[0]--;
    }

    /** A statement begins to run on this thread. */
    static void enter(final FrostlakeParser.StatementContext statement) {
        RUNNING.get().addLast(statement);
    }

    /** The statement {@link #enter} began has run. */
    static void leave() {
        RUNNING.get().pollLast();
    }

    /**
     * Whether no statement runs on this thread: one about to begin is the outermost, inside no other.
     *
     * @return true where the thread runs none
     */
    static boolean noneRunning() {
        return RUNNING.get().isEmpty();
    }

    /**
     * The statement that last began on this thread and has not ended.
     *
     * @return the statement, or null where none runs
     */
    static FrostlakeParser.StatementContext innermost() {
        return RUNNING.get().peekLast();
    }

    /**
     * Whether a statement running on this thread holds rows it has read, or may hold some.
     *
     * @return false where giving the engine up loses nothing a running statement goes on over
     */
    static boolean any() {
        if (READING.get()[0] > 0) {
            return true;
        }
        for (final FrostlakeParser.StatementContext statement : RUNNING.get()) {
            if (holds(statement)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a request's text holds a statement that waits with the engine given up: one that calls SYSTEM$WAIT and
     * holds no rows. Such a request takes the engine alone, which the wait then gives up, where one that only read
     * would keep sharing it for the wait and hold up every session behind the first that asks for the engine alone.
     * A text that does not parse is none.
     *
     * @param sql the request's text
     * @return true when a wait of the request gives the engine up
     */
    public static boolean waitsReleased(final String sql) {
        if (!callsWait(sql)) {
            return false;
        }
        try {
            int statements = 0;
            boolean waits = false;
            for (final FrostlakeParser.FlowChainContext chain : QueryExecutor.parsedScriptQuietly(sql).flowChain()) {
                for (final FrostlakeParser.StatementContext statement : chain.statement()) {
                    if (waitsReleased(statement)) {
                        return true;
                    }
                    statements++;
                    waits |= callsWait(statement);
                }
            }
            // A statement among several that reads rows sleeps its waits once it has them, the engine given up then,
            // and the request goes on afterwards (see DeferredWaits).
            return waits && statements > 1;
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    /**
     * Whether a request's text holds more than one statement. A text that does not parse holds none.
     *
     * @param sql the request's text
     * @return true for a request of several statements
     */
    public static boolean several(final String sql) {
        try {
            int statements = 0;
            for (final FrostlakeParser.FlowChainContext chain : QueryExecutor.parsedScriptQuietly(sql).flowChain()) {
                statements += chain.statement().size();
            }
            return statements > 1;
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    /**
     * Whether a statement waits with the engine given up: it calls SYSTEM$WAIT itself, not through a statement it
     * carries, and holds no rows.
     *
     * @param statement the statement
     * @return true when a wait of the statement gives the engine up
     */
    static boolean waitsReleased(final FrostlakeParser.StatementContext statement) {
        return !holds(statement) && callsWait(statement);
    }

    /**
     * Whether a text calls SYSTEM$WAIT anywhere.
     *
     * @param sql the text
     * @return true when one of its words is the function's name
     */
    static boolean callsWait(final String sql) {
        for (final Token token : ReadOnlyRequest.tokens(sql)) {
            if (token.getType() == FrostlakeLexer.SYSTEM_FUNC && WAIT.equalsIgnoreCase(token.getText())) {
                return true;
            }
        }
        return false;
    }

    private static boolean callsWait(final ParseTree tree) {
        if (tree instanceof TerminalNode) {
            final TerminalNode word = (TerminalNode) tree;
            return word.getSymbol().getType() == FrostlakeLexer.SYSTEM_FUNC && WAIT.equalsIgnoreCase(word.getText());
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            // A statement the statement carries is judged for itself as it begins.
            if (!(tree.getChild(i) instanceof FrostlakeParser.StatementContext) && callsWait(tree.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a statement goes on over rows it read. A query does when it reads a relation; a block's SELECT ... INTO
     * the same way, and its LET, assignment or RETURN of an expression that reads one; a block, a CALL and the other
     * statements of a block hold none themselves, nor does a statement that begins or ends a transaction or sets a
     * session variable. Any other statement may.
     */
    private static boolean holds(final FrostlakeParser.StatementContext statement) {
        if (statement.queryStatement() != null || statement.proceduralStatement() != null) {
            return readsOn(statement);
        }
        return statement.transactionStatement() == null && statement.sessionSetStatement() == null
            && statement.sessionUnsetStatement() == null;
    }

    /**
     * Whether a statement reads rows, goes on over them and changes nothing: a query that reads a relation, a block's
     * SELECT ... INTO, and its LET, assignment or RETURN of an expression that reads one. Once such a statement has
     * ended nothing of it is read again.
     *
     * @param statement the statement
     * @return true for a statement that only reads and holds what it read until it ends
     */
    static boolean readsOn(final FrostlakeParser.StatementContext statement) {
        if (statement.queryStatement() != null) {
            return readsRelation(statement);
        }
        final FrostlakeParser.ProceduralStatementContext procedural = statement.proceduralStatement();
        return procedural != null && (procedural.selectIntoStatement() != null || givesAValue(procedural))
            && readsRelation(procedural);
    }

    /** A LET, an assignment or a RETURN of an expression's value: it works the expression out and runs no statement. */
    private static boolean givesAValue(final FrostlakeParser.ProceduralStatementContext procedural) {
        return procedural.letStatement() != null && procedural.letStatement().booleanExpr() != null
            || procedural.assignmentStatement() != null && procedural.assignmentStatement().booleanExpr() != null
            || procedural.returnStatement() != null && procedural.returnStatement().booleanExpr() != null;
    }

    /**
     * Whether a part of an expression, as parsed, holds a query that reads a relation.
     *
     * @param part the part's tree
     * @return true when evaluating the part reads rows
     */
    static boolean readsRowsInAQuery(final ParseTree part) {
        if (part instanceof FrostlakeParser.SelectStatementContext) {
            return readsRelation(part);
        }
        for (int i = 0; i < part.getChildCount(); i++) {
            if (readsRowsInAQuery(part.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /** Whether a query's tree reads a relation anywhere: a FROM clause's, a common table expression, TABLE name. */
    private static boolean readsRelation(final ParseTree tree) {
        if (tree instanceof FrostlakeParser.TableReferenceContext || tree instanceof FrostlakeParser.WithClauseContext
                || tree instanceof FrostlakeParser.TableQueryNameContext) {
            return true;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (readsRelation(tree.getChild(i))) {
                return true;
            }
        }
        return false;
    }
}
