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
import dev.frostlake.metastore.model.DefaultValueExpression;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.SqlCharStream;
import dev.frostlake.security.SessionSettings;

import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;

import java.util.HashSet;
import java.util.List;


/**
 * Whether a request is one DML statement that may compute its changes beside other sessions' statements (see
 * {@code OptimisticWrite}): an INSERT, into one table or several, an UPDATE, a DELETE, a MERGE or a TRUNCATE, which
 * reaches nothing but tables' rows on its way, and draws nothing but the values of sequences and identity columns.
 * Whatever else a statement could move or read while it computes keeps it running alone: a stream over anything but
 * a table, a body one of its names stands for that may write, a system function, a stage, a table read as it was at
 * a point, a handler that may act outside the engine (see {@link ReadOnlyBodies#reachesHandler}), which a statement
 * computed again would call again. A stream over a table is read as a table is: a statement that listed its changes
 * before another session consumed them runs again.
 */
public final class ParallelDmlRequest {

    private ParallelDmlRequest() {
    }

    /**
     * Whether the request's own text is such a statement. A text that does not parse is none.
     *
     * @param sql the request's text
     * @return true when the text is one INSERT, UPDATE, DELETE, MERGE or TRUNCATE that calls nothing that acts
     */
    public static boolean candidate(final String sql) {
        try {
            final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(sql);
            if (script.flowChain().size() != 1 || script.flowChain().get(0).statement().size() != 1) {
                return false;
            }
            return candidate(script.flowChain().get(0).statement().get(0), sql);
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    /**
     * Whether the request's own text is one COMMIT or ROLLBACK. A text that does not parse is none.
     *
     * @param sql the request's text
     * @return true when the request ends the session's transaction and does nothing else
     */
    public static boolean endsTransaction(final String sql) {
        try {
            final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(sql);
            if (script.flowChain().size() != 1 || script.flowChain().get(0).statement().size() != 1) {
                return false;
            }
            final FrostlakeParser.TransactionStatementContext ends =
                script.flowChain().get(0).statement().get(0).transactionStatement();
            return ends != null && (ends.COMMIT() != null || ends.ROLLBACK() != null);
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    /**
     * Whether a statement is one a request of its own would be a candidate as (see {@link #candidate(String)}).
     *
     * @param statement the statement
     * @param text      its text
     * @return true when it is one INSERT, UPDATE, DELETE, MERGE or TRUNCATE that calls nothing that acts
     */
    static boolean candidate(final FrostlakeParser.StatementContext statement, final String text) {
        final FrostlakeParser.DmlStatementContext dml = statement.dmlStatement();
        if (dml == null) {
            // A TRUNCATE empties its table as a DELETE of every row does.
            return statement.ddlStatement() != null && statement.ddlStatement().truncateStatement() != null
                && ReadOnlyRequest.tokenRefusal(text, false) == null && !readsBesideRows(text);
        }
        // An INSERT OVERWRITE empties its target as a TRUNCATE does, and a multi-table INSERT writes each of its
        // targets as an INSERT writes its one: all of it is the statement's own until it applies.
        final boolean plain = dml.insertStatement() != null || dml.multiTableInsertStatement() != null
            || dml.updateStatement() != null || dml.deleteStatement() != null || dml.mergeStatement() != null;
        // A NEXTVAL may stay: a sequence hands each value out once, whoever draws beside whom.
        return plain && ReadOnlyRequest.tokenRefusal(text, false) == null && !readsBesideRows(text);
    }

    /**
     * Whether a text reads something other than the rows of tables it names, as they stand: a system function, a
     * stage, a table as it was at a point or the changes made to it since one, or a table named by a variable.
     */
    static boolean readsBesideRows(final String sql) {
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(sql));
        lexer.removeErrorListeners();
        final CommonTokenStream stream = new CommonTokenStream(lexer);
        stream.fill();
        final List<Token> tokens = stream.getTokens();
        for (int i = 0; i < tokens.size(); i++) {
            final Token token = tokens.get(i);
            final int type = token.getType();
            if (type == FrostlakeLexer.SYSTEM_FUNC || type == FrostlakeLexer.AT || type == FrostlakeLexer.BEFORE
                    || type == FrostlakeLexer.CHANGES || "AT".equalsIgnoreCase(token.getText())) {
                return true;
            }
            // A name a block's variable holds is known only as the statement runs.
            if (namedByVariable(tokens, i)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a text names an object through a variable or an expression, {@code IDENTIFIER(:t)}: what the name
     * stands for, and so what the statement reaches, is known only as it runs.
     *
     * @param sql the text
     * @return true when one of its names is not written in it
     */
    static boolean namesByVariable(final String sql) {
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(sql));
        lexer.removeErrorListeners();
        final CommonTokenStream stream = new CommonTokenStream(lexer);
        stream.fill();
        final List<Token> tokens = stream.getTokens();
        for (int i = 0; i < tokens.size(); i++) {
            if (namedByVariable(tokens, i)) {
                return true;
            }
        }
        return false;
    }

    private static boolean namedByVariable(final List<Token> tokens, final int i) {
        return "IDENTIFIER".equalsIgnoreCase(tokens.get(i).getText()) && i + 2 < tokens.size()
            && tokens.get(i + 1).getType() == FrostlakeLexer.LPAREN
            && tokens.get(i + 2).getType() != FrostlakeLexer.STRING_LITERAL
            && tokens.get(i + 2).getType() != FrostlakeLexer.SESSION_VAR_REF;
    }

    /**
     * Whether a candidate reaches nothing but tables' rows through the names it holds. A catalog that cannot be read
     * through keeps the request running alone.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the request's text
     * @param session the settings of the session the request runs in, or null
     * @return true when the request may compute beside others
     */
    public static boolean reachesRowsOnly(final Catalog catalog, final String sql, final SessionSettings session) {
        try {
            if (ReadOnlyBodies.reachWrite(catalog, sql, session)
                    || ReadOnlyBodies.reachesDerivedStream(catalog, sql, session)
                    || ReadOnlyBodies.reachesHandler(catalog, sql, session)) {
                return false;
            }
            for (final String name : new HashSet<String>(ReadOnlyRequest.names(sql, session))) {
                for (final Table table : ReadOnlyBodies.tablesNamed(catalog, name)) {
                    if (drawsValues(table, catalog, session)) {
                        return false;
                    }
                }
            }
            return true;
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * Whether a DML statement reaches a handler that may act outside the engine (see
     * {@link ReadOnlyBodies#reachesHandler}), through the names it holds or through a default of a table it names.
     * Such a statement is computed once: it holds all of the data from its start, or the engine, rather than its
     * database with the data shared (see {@link DatabaseLocalStatements#heldDataIn}). A catalog that cannot be read
     * through is taken to hold such a handler.
     *
     * @param catalog the catalog, held still by the engine's shared lock
     * @param sql     the statement's text
     * @param session the settings of the session the statement runs in, or null
     * @return true when the statement may call such a handler
     */
    static boolean reachesHandler(final Catalog catalog, final String sql, final SessionSettings session) {
        try {
            if (ReadOnlyBodies.reachesHandler(catalog, sql, session)) {
                return true;
            }
            for (final String name : new HashSet<String>(ReadOnlyRequest.names(sql, session))) {
                for (final Table table : ReadOnlyBodies.tablesNamed(catalog, name)) {
                    for (final TableColumn column : table.getColumns()) {
                        if (column.getDefaultValue() instanceof DefaultValueExpression) {
                            final String text =
                                ((DefaultValueExpression) column.getDefaultValue()).getExpressionText();
                            if (text != null && ReadOnlyBodies.reachesHandler(catalog, text, session)) {
                                return true;
                            }
                        }
                    }
                }
            }
            return false;
        } catch (final RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether writing a table's row may do more than draw values and store rows: a default whose expression reaches
     * a write as a request's text does, or a handler that may act outside the engine. An identity column and a
     * default that draws from a sequence only draw: each value is handed out once, and a statement that runs again
     * leaves a gap, as a sequence may.
     */
    private static boolean drawsValues(final Table table, final Catalog catalog, final SessionSettings session) {
        for (final TableColumn column : table.getColumns()) {
            if (column.getDefaultValue() instanceof DefaultValueExpression) {
                final String text = ((DefaultValueExpression) column.getDefaultValue()).getExpressionText();
                if (text != null && (ReadOnlyRequest.tokenRefusal(text, false) != null
                        || ReadOnlyBodies.reachWrite(catalog, text, session)
                        || ReadOnlyBodies.reachesHandler(catalog, text, session))) {
                    return true;
                }
            }
        }
        return false;
    }
}
