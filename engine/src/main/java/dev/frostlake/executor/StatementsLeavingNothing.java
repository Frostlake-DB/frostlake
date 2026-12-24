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

/**
 * Whether a request is one statement that leaves its session nothing to take along when the session ends beside a
 * transaction, which the session itself tells: it creates no object, temporary or not, and puts no file on a
 * stage. Such are an INSERT, into one table or several, an UPDATE, a DELETE and a MERGE that call nothing that
 * acts on the server; a BEGIN, a COMMIT and a ROLLBACK; and a statement that changes its session alone (see
 * {@link SessionOnlyRequest}). What such a statement calls creates nothing either: a function has no session to
 * send a statement in, and a procedure called in a FROM clause may only read (see
 * {@link FromClauseProcedureJobs}).
 *
 * <p>A session whose requests were all such statements, or only read, has no temporary object, and ends without
 * the catalog being read for one.
 */
public final class StatementsLeavingNothing {

    /** The longest text judged: a longer one is taken to leave something, rather than read a second time. */
    private static final int JUDGED_CHARACTERS = 1 << 16;

    private StatementsLeavingNothing() {
    }

    /**
     * Whether a request's own text is such a statement. A text that does not parse is none.
     *
     * @param sql the request's text
     * @return true when the request can leave nothing but a transaction
     */
    public static boolean judged(final String sql) {
        if (sql == null || sql.length() > JUDGED_CHARACTERS) {
            return false;
        }
        try {
            final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(sql);
            if (script.flowChain().size() != 1 || script.flowChain().get(0).statement().size() != 1) {
                return false;
            }
            final FrostlakeParser.StatementContext statement = script.flowChain().get(0).statement().get(0);
            if (statement.transactionStatement() != null) {
                return true;
            }
            final FrostlakeParser.DmlStatementContext dml = statement.dmlStatement();
            if (dml != null) {
                // A COPY may write the files of a stage; a TO_QUERY may run a procedure.
                return dml.copyIntoStatement() == null && ReadOnlyRequest.tokenRefusal(sql, false) == null;
            }
            return SessionOnlyRequest.candidate(sql);
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }
}
