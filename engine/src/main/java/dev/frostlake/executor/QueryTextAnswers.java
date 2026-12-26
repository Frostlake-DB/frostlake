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

import dev.frostlake.executor.expressions.SubqueryTypeRanking;
import dev.frostlake.executor.operators.ResultSetProvider;
import dev.frostlake.executor.udf.HandlerStateScope;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import dev.frostlake.transaction.TableLockWait;

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.misc.Interval;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the CALLs of a statement's TO_QUERY texts answered. The engine reads a FROM item more than once - for its
 * columns, for the types of the expressions around it, for its rows - and a procedure runs once for the statement,
 * whatever it writes: a FROM item written in one place answers each reading with what its first one was answered, a
 * refusal included. Two FROM items call it twice.
 *
 * <p>The answers are the running statement's. Each run of a statement that is run again, its changes dropped, calls
 * anew, and so does each statement of a block, and a loop's condition or value read again after the loop's body ran.
 */
public final class QueryTextAnswers {

    private static final ThreadLocal<QueryTextAnswers> RUNNING = new ThreadLocal<QueryTextAnswers>();

    private final Map<List<Object>, Object> answers = new HashMap<>();
    private ParserRuleContext item;

    private QueryTextAnswers() {
    }

    /**
     * A statement starts to run.
     *
     * @return the answers of what ran it, to hand to {@link #restore}
     */
    public static QueryTextAnswers begin() {
        final QueryTextAnswers outer = RUNNING.get();
        RUNNING.set(new QueryTextAnswers());
        return outer;
    }

    /**
     * A query starts to run: a statement of its own, or a part of the one running, whose answers it shares.
     *
     * @return what {@link #begin} answers
     */
    static QueryTextAnswers beginQuery() {
        final QueryTextAnswers outer = RUNNING.get();
        return outer != null ? outer : begin();
    }

    /**
     * A body of statements starts to run, each of which has answers of its own.
     *
     * @return what {@link #begin} answers
     */
    static QueryTextAnswers beginBody() {
        final QueryTextAnswers outer = RUNNING.get();
        RUNNING.remove();
        return outer;
    }

    /** Puts back the answers of the statement that ran what has ended. */
    public static void restore(final QueryTextAnswers outer) {
        if (outer == null) {
            RUNNING.remove();
        } else {
            RUNNING.set(outer);
        }
    }

    /** A loop's body has run: what the loop reads next it reads anew. */
    static void bodyRan() {
        final QueryTextAnswers running = RUNNING.get();
        if (running != null) {
            running.answers.clear();
        }
    }

    /**
     * A FROM item starts to be read.
     *
     * @param item the item
     * @return the item read until now, to hand to {@link #leaveItem}
     */
    static ParserRuleContext enterItem(final ParserRuleContext item) {
        final QueryTextAnswers running = RUNNING.get();
        if (running == null) {
            return null;
        }
        final ParserRuleContext outer = running.item;
        running.item = item;
        return outer;
    }

    /** The FROM item {@link #enterItem} was told of has been read. */
    static void leaveItem(final ParserRuleContext outer) {
        final QueryTextAnswers running = RUNNING.get();
        if (running != null) {
            running.item = outer;
        }
    }

    /**
     * What a CALL answers where the running statement's FROM item holds it.
     *
     * @param call   the CALL's text
     * @param caller runs it
     * @return its answer, the caller's to keep
     */
    static ResultSet answer(final String call, final ResultSetProvider caller) {
        final QueryTextAnswers running = RUNNING.get();
        if (running == null || running.item == null) {
            return caller.getResultSet();
        }
        final List<Object> key = keyOf(running.item, call);
        Object answer = running.answers.get(key);
        if (answer == null) {
            try {
                answer = called(caller);
            } catch (final TableLockWait held) {
                // The statement waits and runs again.
                throw held;
            } catch (final RuntimeException refused) {
                answer = refused;
            }
            if (answer != null) {
                running.answers.put(key, answer);
            }
        }
        if (answer instanceof RuntimeException) {
            throw (RuntimeException) answer;
        }
        return answer == null ? null : copy((ResultSet) answer);
    }

    /** A FROM item is told by the text it stands in and its place there: a subquery's text is parsed more than once. */
    private static List<Object> keyOf(final ParserRuleContext item, final String call) {
        final CharStream text = item.getStart().getInputStream();
        final List<Object> key = new ArrayList<>(3);
        key.add(text == null || text.size() == 0 ? "" : text.getText(Interval.of(0, text.size() - 1)));
        key.add(item.getStart().getStartIndex());
        key.add(call);
        return key;
    }

    /**
     * Runs the CALL as a body: what its statements call is theirs, and they run in full where the FROM item is read
     * for its shape alone, whose answer the reading of its rows is given.
     */
    private static ResultSet called(final ResultSetProvider caller) {
        final QueryTextAnswers outer = beginBody();
        final HandlerStateScope shapeOnly = RelationShapeOnly.suspend();
        final Map<String, Object> compiling = SubqueryCompilation.begin(null);
        final String waived = UnreadRowItems.begin(null);
        final String scalarBody = ScalarBodyRowItems.begin(null);
        final boolean ranking = SubqueryTypeRanking.begin(false);
        try {
            return caller.getResultSet();
        } finally {
            SubqueryTypeRanking.end(ranking);
            ScalarBodyRowItems.end(scalarBody);
            UnreadRowItems.end(waived);
            SubqueryCompilation.end(compiling);
            RelationShapeOnly.resume(shapeOnly);
            restore(outer);
        }
    }

    private static ResultSet copy(final ResultSet answer) {
        final List<Row> rows = new ArrayList<>(answer.getRows().size());
        for (final Row row : answer.getRows()) {
            rows.add(new Row(new ArrayList<>(row.getValues())));
        }
        return new ResultSet(answer.getColumns(), rows);
    }
}
