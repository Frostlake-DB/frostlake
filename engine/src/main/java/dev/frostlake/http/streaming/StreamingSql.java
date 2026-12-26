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

package dev.frostlake.http.streaming;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.PreparingSession;
import dev.frostlake.executor.commands.FailureCode;
import dev.frostlake.executor.copy.StreamedBatch;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;

import java.util.ArrayList;
import java.util.List;

/**
 * The statements of one streaming request, run in the request's own session through the engine's ordinary path:
 * each is admitted, locked, committed and logged as the same statement sent by any client is. The statement that
 * loads a batch reads its rows from the streaming source, which holds them for that statement alone.
 *
 * <p>The request's first statement carries its entry (see {@link StreamingEntry}): the request is let in, finds
 * its pipe and is placed under what that statement holds of the engine, so a request of one statement waits for
 * the engine once. The entry's own statements run through the session that statement prepares, and are no
 * statements of the engine's history.
 */
public final class StreamingSql {

    private final ConcurrentDatabaseEngine engine;
    private final SessionContext session;
    /** The session a request's entry runs its statements through, under what the request holds; else null. */
    private final PreparingSession held;
    /** The request's entry, until its first statement has carried it. */
    private StreamingEntry entry;

    /**
     * @param engine  the engine
     * @param session the request's session
     * @param entry   what the request does as its first statement takes the engine
     */
    public StreamingSql(final ConcurrentDatabaseEngine engine, final SessionContext session,
                        final StreamingEntry entry) {
        this.engine = engine;
        this.session = session;
        this.held = null;
        this.entry = entry;
    }

    /**
     * The statements of a request's entry, run under what the request holds.
     *
     * @param held the session the request prepares
     */
    StreamingSql(final PreparingSession held) {
        this.engine = null;
        this.session = null;
        this.held = held;
    }

    /**
     * Signs the request's user in, for an entry.
     *
     * @param loginName the login name given
     * @param password  the password given
     * @return false where they stand for no user who may sign in
     */
    boolean signIn(final String loginName, final String password) {
        return held.signIn(loginName, password);
    }

    /**
     * Runs a statement.
     *
     * @param sql the statement
     * @return its last result, or null where it answers none
     * @throws StreamingStatementFailure where the engine refuses it
     * @throws StreamingRefusal          where the request's entry is refused
     * @throws StreamingPipeMoved        where the entry found another pipe than the request read its rows for
     */
    public ResultSet run(final String sql) {
        return run(sql, null);
    }

    /**
     * Loads rows by a statement that reads them from the streaming source: the rows are handed to the engine as
     * values for the time the statement runs, and are no part of its text.
     *
     * @param sql  the statement, as {@link StreamingPipe#insert} writes it
     * @param rows the rows it loads, none for a statement run to see that it compiles
     * @throws StreamingStatementFailure where the engine refuses it
     * @throws StreamingRefusal          where the request's entry is refused
     * @throws StreamingPipeMoved        where the entry found another pipe than the request read its rows for
     */
    public void load(final String sql, final List<StreamingRow> rows) {
        final List<Object> values = new ArrayList<>(rows.size());
        for (final StreamingRow row : rows) {
            values.add(row.value());
        }
        run(sql, StreamedBatch.of(values));
    }

    /**
     * Makes the request's entry where no statement of the request has carried it: a request that runs none - every
     * row of its batch was unreadable - still finds its pipe, and is refused where the pipe is not there.
     *
     * @throws StreamingStatementFailure where the session cannot be placed
     * @throws StreamingRefusal          where the entry is refused
     * @throws StreamingPipeMoved        where the entry found another pipe than the request read its rows for
     */
    public void enter() {
        final StreamingEntry entering = entry;
        entry = null;
        if (entering != null) {
            engine.prepare(session, entering);
            entering.settle();
        }
    }

    private ResultSet run(final String sql, final ResultSet batch) {
        if (held != null) {
            try {
                return held.run(sql);
            } catch (final RuntimeException refused) {
                final FailureCode family = FailureCode.ofClient(refused);
                throw new StreamingStatementFailure(FailureCode.messageOf(refused),
                    family == null ? null : family.state(), refused);
            }
        }
        final StreamingEntry entering = entry;
        entry = null;
        final ExecutionResult result;
        try {
            if (batch != null) {
                StreamedBatch.handOver(batch);
            }
            try {
                result = engine.execute(sql, session, null, entering);
            } finally {
                if (batch != null) {
                    StreamedBatch.release();
                }
            }
        } catch (final RuntimeException refused) {
            final FailureCode family = FailureCode.ofClient(refused);
            throw new StreamingStatementFailure(FailureCode.messageOf(refused),
                family == null ? null : family.state(), refused, StreamedBatch.takeRefused());
        }
        if (result == null) {
            // The entry kept the statement from running, and tells why.
            entering.settle();
            throw new IllegalStateException("A streaming request's entry ended without a reason");
        }
        if (!result.isSuccess()) {
            final FailureCode family = FailureCode.ofClientMessage(result.getErrorMessage());
            throw new StreamingStatementFailure(String.valueOf(result.getErrorMessage()),
                family == null ? null : family.state(), null, StreamedBatch.takeRefused());
        }
        final List<ResultSet> results = result.getResultSets();
        return results == null || results.isEmpty() ? null : results.get(results.size() - 1);
    }

    /**
     * Runs a statement whose refusal changes nothing for the request: the end of a transaction that may be gone.
     *
     * @param sql the statement
     */
    public void attempt(final String sql) {
        try {
            run(sql);
        } catch (final StreamingStatementFailure ignored) {
            // The transaction ended with the statement that failed in it.
        }
    }
}
