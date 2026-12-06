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

import dev.frostlake.metastore.Catalog;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.SqlCharStream;
import dev.frostlake.security.SessionSettings;

import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Whether a request is one query that may read without holding the engine's data (see {@code OptimisticRead}): a
 * SELECT that reaches nothing but tables' rows. A query that reads what a statement changes beside the rows as it
 * applies - a stream, the engine's own views of its sessions, transactions and history, a table as it was at a point -
 * holds the data as before.
 */
public final class ParallelReadRequest {

    /** The table functions that read no state of the engine. */
    private static final Set<String> ROW_FUNCTIONS = Set.of("GENERATOR", "FLATTEN", "SPLIT_TO_TABLE",
        "STRTOK_SPLIT_TO_TABLE", "RESULT_SCAN");

    /** The names under which the engine's own views are reached. */
    private static final Set<String> ENGINE_VIEWS = Set.of("SNOWFLAKE", "INFORMATION_SCHEMA", "ACCOUNT_USAGE");

    private ParallelReadRequest() {
    }

    /**
     * Whether the request's own text is such a query. A text that does not parse is none.
     *
     * @param sql the request's text
     * @return true when the text is one query that names nothing but relations and functions over rows
     */
    public static boolean candidate(final String sql) {
        try {
            final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(sql);
            if (script.flowChain().size() != 1 || script.flowChain().get(0).statement().size() != 1
                    || script.flowChain().get(0).statement().get(0).queryStatement() == null) {
                return false;
            }
            return readsRowsOnly(sql);
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    /**
     * Whether a query's own text names nothing but relations and functions over rows.
     *
     * @param sql the query's text
     * @return true when it reads no stage, no table as it was at a point, and no state of the engine
     */
    static boolean readsRowsOnly(final String sql) {
        return !ParallelDmlRequest.readsBesideRows(sql) && !readsEngineState(sql);
    }

    /**
     * Whether a candidate reaches nothing but tables' rows through the names it holds. A catalog that cannot be read
     * through keeps the request holding the data.
     *
     * @param catalog  the catalog, held still by the engine's shared lock
     * @param sql      the request's text
     * @param session  the settings of the session the request runs in, or null
     * @param database the session's current database, or null
     * @param schema   the session's current schema, or null
     * @return true when the request may read without holding the data
     */
    public static boolean reachesRowsOnly(final Catalog catalog, final String sql, final SessionSettings session,
                                          final String database, final String schema) {
        try {
            if (ReadOnlyBodies.reachesStream(catalog, sql, session)) {
                return false;
            }
            for (final String name : ReadOnlyRequest.names(sql, session)) {
                if (ENGINE_VIEWS.contains(name)) {
                    return false;
                }
            }
            return (database == null || !ENGINE_VIEWS.contains(database.toUpperCase(Locale.ROOT)))
                && (schema == null || !ENGINE_VIEWS.contains(schema.toUpperCase(Locale.ROOT)));
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }

    /** Whether a text calls a table function that may read the engine's own state. */
    private static boolean readsEngineState(final String sql) {
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(sql));
        lexer.removeErrorListeners();
        final CommonTokenStream stream = new CommonTokenStream(lexer);
        stream.fill();
        final List<Token> tokens = stream.getTokens();
        for (int i = 0; i + 2 < tokens.size(); i++) {
            if (tokens.get(i).getType() == FrostlakeLexer.TABLE && tokens.get(i + 1).getType() == FrostlakeLexer.LPAREN
                    && !ROW_FUNCTIONS.contains(tokens.get(i + 2).getText().toUpperCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
