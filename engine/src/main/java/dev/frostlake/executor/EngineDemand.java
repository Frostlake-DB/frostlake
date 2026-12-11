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

/**
 * A statement that began sharing the engine and finds, before it has changed anything, that it needs the engine
 * alone: it stops, and is run again from its start holding the engine (see {@code SQLCommandVisitor#visitStatement}).
 *
 * <p>Two kinds of statement are watched so. A DML statement whose source is a TO_QUERY call holds the data alone
 * and shares the engine; the text the call runs is known only when the call is reached - a block's variable, a
 * bind - and it may be a CALL, whose procedure changes what it is written to change. A text that is a query and
 * reaches nothing that changes the catalog runs under what the statement holds, any other asks for the engine;
 * nothing of the statement has been written by then, since its source is worked out before its first row is
 * stored. And a statement that holds one database alone asks for the engine where it finds that it must change
 * another database's objects too.
 *
 * <p>The watch is the statement's own. A statement run inside it - the query a text holds, a routine's body - is
 * judged for itself as it begins.
 */
public final class EngineDemand {

    private static final ThreadLocal<Object[]> STATE = new ThreadLocal<Object[]>() {
        @Override
        protected Object[] initialValue() {
            // The statement the guard is on, and the statement that asked for the engine.
            return new Object[2];
        }
    };

    private EngineDemand() {
    }

    /**
     * A statement begins.
     *
     * @param statement the statement to guard, or null for one that needs no guard
     * @return what to hand to {@link #end}
     */
    static Object begin(final Object statement) {
        final Object[] state = STATE.get();
        final Object enclosing = state[0];
        state[0] = statement;
        return enclosing;
    }

    /**
     * The statement {@link #begin} was called for has ended.
     *
     * @param enclosing what {@link #begin} answered
     */
    static void end(final Object enclosing) {
        STATE.get()[0] = enclosing;
    }

    /**
     * A TO_QUERY call is about to run a text.
     *
     * @param keeps whether the text is a query that reaches nothing which changes the catalog
     * @throws RuntimeException where the statement the call stands in is guarded and the text is no such query:
     *     the statement is run again alone
     */
    static void running(final boolean keeps) {
        final Object[] state = STATE.get();
        if (state[0] != null && !keeps) {
            state[1] = state[0];
            throw new RuntimeException("The statement needs the engine alone.");
        }
    }

    /** Whether the statement running on this thread is watched. */
    static boolean guarding() {
        return STATE.get()[0] != null;
    }

    /**
     * The statement running on this thread, which has changed nothing yet, needs the engine alone. Nothing happens
     * where it is not watched: it holds the engine already, or runs on an engine whose requests run one at a time.
     *
     * @throws RuntimeException where the statement is watched: it is run again alone
     */
    public static void demand() {
        running(false);
    }

    /**
     * Whether a statement that failed did so because a text it ran asked for the engine; asked once, the answer
     * is forgotten.
     *
     * @param statement the statement
     * @return true when the statement is to be run again holding the engine alone
     */
    static boolean asked(final Object statement) {
        final Object[] state = STATE.get();
        if (state[1] != null && state[1] == statement) {
            state[1] = null;
            return true;
        }
        return false;
    }
}
