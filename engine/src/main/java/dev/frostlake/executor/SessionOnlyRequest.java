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

/**
 * Whether a request is one statement that changes nothing but its own session: a USE - of a database, a schema, a
 * warehouse, a role or secondary roles - a SET or an UNSET of session variables, an ALTER SESSION of parameters other
 * than AUTOCOMMIT. What such a statement writes is the session's own, bound to the thread that serves it, so it
 * shares the engine as a query does, and reads what its names and values reach as one. An ALTER SESSION that names
 * AUTOCOMMIT, which may commit the session's transaction, is none.
 */
public final class SessionOnlyRequest {

    private SessionOnlyRequest() {
    }

    /**
     * Whether the request's own text is such a statement. A text that does not parse is none.
     *
     * @param sql the request's text
     * @return true when the request changes its session alone
     */
    public static boolean candidate(final String sql) {
        try {
            final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(sql);
            if (script.flowChain().size() != 1 || script.flowChain().get(0).statement().size() != 1) {
                return false;
            }
            final FrostlakeParser.StatementContext statement = script.flowChain().get(0).statement().get(0);
            // A value may be a query's: it reads as a request that only reads does, and moves nothing.
            return changesSessionOnly(statement) && ReadOnlyRequest.tokenRefusal(sql) == null
                && !ParallelDmlRequest.readsBesideRows(sql);
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    /**
     * Whether such a request reads no row either: a USE, or an ALTER SESSION, with no query among its values. It
     * shares the engine and holds none of the data, so it does not wait behind the statements that apply their
     * changes.
     *
     * @param sql the request's text, a {@link #candidate}
     * @return true when the request needs none of the data
     */
    public static boolean readsNoRows(final String sql) {
        try {
            final FrostlakeParser.StatementContext statement =
                QueryExecutor.parsedScriptQuietly(sql).flowChain().get(0).statement().get(0);
            final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
            if (ddl == null || ddl.useStatement() == null && ddl.alterStatement() == null) {
                return false;
            }
            for (final Token token : ReadOnlyRequest.tokens(sql)) {
                final int type = token.getType();
                if (type == FrostlakeLexer.SELECT || type == FrostlakeLexer.WITH || type == FrostlakeLexer.TABLE
                        || type == FrostlakeLexer.SESSION_VAR_REF) {
                    return false;
                }
            }
            return true;
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    private static boolean changesSessionOnly(final FrostlakeParser.StatementContext statement) {
        if (statement.sessionSetStatement() != null || statement.sessionUnsetStatement() != null) {
            return true;
        }
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        if (ddl == null) {
            return false;
        }
        if (ddl.useStatement() != null) {
            return true;
        }
        final FrostlakeParser.AlterStatementContext alter = ddl.alterStatement();
        return alter != null && alter.SESSION() != null && alter.ACCOUNT() == null && alter.sessionAction() != null
            && !namesAutoCommit(alter.sessionAction());
    }

    private static boolean namesAutoCommit(final FrostlakeParser.SessionActionContext action) {
        for (final FrostlakeParser.SessionAssignmentContext set : action.sessionAssignment()) {
            if (isAutoCommit(set.sessionParameter())) {
                return true;
            }
        }
        for (final FrostlakeParser.SessionParameterContext unset : action.sessionParameter()) {
            if (isAutoCommit(unset)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a parameter's name, quoted or not, is AUTOCOMMIT. */
    private static boolean isAutoCommit(final FrostlakeParser.SessionParameterContext parameter) {
        return "AUTOCOMMIT".equalsIgnoreCase(parameter.getText().replace("\"", ""));
    }
}
