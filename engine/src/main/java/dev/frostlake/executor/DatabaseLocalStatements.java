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

import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.transaction.TransactionManager;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Whether a statement changes the objects of one database and nothing else, so that a request running beside other
 * sessions' may run it holding that database alone and sharing the engine (see
 * {@code ScriptedRequest}): a CREATE or a DROP of a table, a view, a stream, a procedure or a function, or an
 * ALTER of a table, in the session's current database, that names no other database. The requests that read that
 * database wait for it; the sessions of every other database run on. Anything else that changes the catalog still
 * takes the engine alone: an account's object, a database or a schema itself, a statement that names another
 * database or a name it reads from a variable, and a statement of an open transaction that cannot be ended
 * holding the data.
 */
public final class DatabaseLocalStatements {

    private DatabaseLocalStatements() {
    }

    /**
     * Whether a statement is of a kind that may be local to one database, by what it is written as.
     *
     * @param statement the statement
     * @return true for a CREATE or DROP of a table, view, stream, procedure or function, and an ALTER TABLE
     */
    static boolean candidate(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        if (ddl == null) {
            return false;
        }
        final FrostlakeParser.CreateStatementContext create = ddl.createStatement();
        if (create != null) {
            final int made = objectWord(create);
            if (made == FrostlakeParser.DATABASE) {
                // A database of this account, plain or a clone; a replica remembers another account's.
                return create.replicaSource == null;
            }
            if (made == FrostlakeParser.TABLE) {
                // One made from a query, or a clone of another table, reads rows holding the data alone.
                return create.TEMPLATE() == null;
            }
            return made == FrostlakeParser.VIEW || made == FrostlakeParser.STREAM
                || made == FrostlakeParser.PROCEDURE || made == FrostlakeParser.FUNCTION;
        }
        final FrostlakeParser.DropStatementContext drop = ddl.dropStatement();
        if (drop != null) {
            final int dropped = objectWord(drop);
            if (dropped == FrostlakeParser.DATABASE) {
                return drop.objectName() != null;
            }
            return dropped == FrostlakeParser.TABLE || dropped == FrostlakeParser.VIEW
                || dropped == FrostlakeParser.STREAM || dropped == FrostlakeParser.PROCEDURE
                || dropped == FrostlakeParser.FUNCTION;
        }
        // A plain table's ALTER: its columns, constraints, properties and name, and a SWAP WITH another table.
        final FrostlakeParser.AlterStatementContext alter = ddl.alterStatement();
        if (alter != null) {
            return alter.TABLE() != null && alter.tableAction() != null && alter.ICEBERG() == null;
        }
        return false;
    }

    /**
     * The word that says what a CREATE or a DROP makes or drops: the first word after the statement's own that is
     * no plain modifier of a table, a view or a routine. A word that makes it another kind of object - MATERIALIZED,
     * DYNAMIC, EXTERNAL, ICEBERG - is answered as itself, and is none of the kinds read here.
     */
    static int objectWord(final ParserRuleContext statement) {
        for (int i = 1; i < statement.getChildCount(); i++) {
            final ParseTree child = statement.getChild(i);
            if (!(child instanceof TerminalNode)) {
                // OR REPLACE, IF NOT EXISTS.
                continue;
            }
            final int word = ((TerminalNode) child).getSymbol().getType();
            if (word == FrostlakeParser.OR || word == FrostlakeParser.REPLACE || word == FrostlakeParser.SECURE
                    || word == FrostlakeParser.RECURSIVE || word == FrostlakeParser.TRANSIENT
                    || word == FrostlakeParser.TEMPORARY || word == FrostlakeParser.TEMP
                    || word == FrostlakeParser.VOLATILE || word == FrostlakeParser.LOCAL
                    || word == FrostlakeParser.GLOBAL) {
                continue;
            }
            return word;
        }
        return Token.INVALID_TYPE;
    }

    /**
     * Whether a statement of such a kind may run holding its database alone: its session commits each statement
     * and has no transaction open, or one that is ended holding the data, the engine keeps no write-ahead log - there the statement is logged holding the
     * engine -, the session stands in a database, and the statement names no other and no name through a variable.
     *
     * @param statement the statement
     * @param text      its text
     * @param executor  the executor running it
     * @return true when the statement changes its session's current database alone
     */
    static boolean holds(final FrostlakeParser.StatementContext statement, final String text,
                         final QueryExecutor executor) {
        if (!candidate(statement) || executor.getEngineConfig().isWalEnabled()) {
            return false;
        }
        final TransactionManager transactions = executor.getTransactionManager();
        if (!transactions.isAutoCommit() || transactions.inAtomicSection()) {
            return false;
        }
        if (transactions.hasActiveTransaction()) {
            // The statement commits the transaction it stands in before it runs: one that is ended holding the
            // data (see ScriptedStep#ENDS_TRANSACTION) is ended so here, where the data is held alone.
            final Long open = transactions.getCurrentTransactionId();
            if (!transactions.isLastingTransaction() || open == null
                    || !transactions.endsOverRowsOnly(open) && !transactions.endsOverRowsAndStreams(open)) {
                return false;
            }
        }
        final FrostlakeParser.CreateStatementContext create = statement.ddlStatement().createStatement();
        if (create != null && create.selectStatement() != null
                && !ReadOnlyBodies.keepsCatalog(executor.getCatalog(), text, executor.boundSessionSettings())) {
            // What its query reaches may change more than its database.
            return false;
        }
        if (changesDatabaseItself(statement)) {
            // It names the database it makes or drops, and a clone's source, which it only reads.
            return databaseNamed(statement, executor) != null && namesNoVariable(text);
        }
        if (madeIn(statement, executor) != null && !tracksChanges(text)) {
            // A table or a view is made in one database, whatever its definition reads of others.
            return namesNoVariable(text);
        }
        final String current = executor.getCatalog().getCurrentDatabase();
        return current != null && namesNoOtherDatabase(text, current);
    }

    /**
     * The database a CREATE TABLE or a CREATE VIEW makes its object in: the one its name is written with, or the
     * session's current one. Such a statement changes that database alone - what its query, its LIKE or its CLONE
     * names of another database is read.
     *
     * @return the database, or null for any other statement and where there is none
     */
    private static String madeIn(final FrostlakeParser.StatementContext statement, final QueryExecutor executor) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        final FrostlakeParser.CreateStatementContext create = ddl == null ? null : ddl.createStatement();
        if (create == null) {
            return null;
        }
        final int made = objectWord(create);
        if (made != FrostlakeParser.TABLE && made != FrostlakeParser.VIEW) {
            return null;
        }
        try {
            final String[] parts = executor.createdNameParts(create);
            if (parts == null || parts.length > 3) {
                return null;
            }
            return parts.length == 3 ? parts[0] : executor.getCatalog().getCurrentDatabase();
        } catch (final RuntimeException unreadable) {
            return null;
        }
    }

    /** Whether a text sets CHANGE_TRACKING, which a view turns on for the tables it reads, wherever they are. */
    private static boolean tracksChanges(final String text) {
        for (final Token token : spoken(text)) {
            if ("CHANGE_TRACKING".equalsIgnoreCase(token.getText())) {
                return true;
            }
        }
        return false;
    }

    /** A CREATE DATABASE or a DROP DATABASE. */
    private static boolean changesDatabaseItself(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        if (ddl == null) {
            return false;
        }
        if (ddl.createStatement() != null) {
            return objectWord(ddl.createStatement()) == FrostlakeParser.DATABASE;
        }
        return ddl.dropStatement() != null && objectWord(ddl.dropStatement()) == FrostlakeParser.DATABASE;
    }

    /**
     * The database a CREATE DATABASE or a DROP DATABASE makes or drops, where it is named by one plain name.
     *
     * @param statement the statement
     * @param executor  the executor running it
     * @return the name as the statement resolves it, or null for any other statement and for a name of several
     *     parts
     */
    private static String databaseNamed(final FrostlakeParser.StatementContext statement,
                                        final QueryExecutor executor) {
        if (!changesDatabaseItself(statement)) {
            return null;
        }
        try {
            final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
            final String[] parts = ddl.createStatement() != null
                ? executor.createdNameParts(ddl.createStatement())
                : ddl.dropStatement().objectName() == null ? null
                    : executor.resolveObjectNameParts(ddl.dropStatement().objectName());
            return parts != null && parts.length == 1 ? parts[0] : null;
        } catch (final RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * The database a statement that holds one alone changes: the one a CREATE DATABASE or a DROP DATABASE names,
     * and for every other statement the session's current one.
     *
     * @param statement the statement
     * @param executor  the executor running it
     * @return the database, or null where there is none to hold
     */
    static String changed(final FrostlakeParser.StatementContext statement, final QueryExecutor executor) {
        final String named = databaseNamed(statement, executor);
        if (named != null) {
            return named;
        }
        if (changesDatabaseItself(statement)) {
            return null;
        }
        final String made = madeIn(statement, executor);
        return made != null ? made : executor.getCatalog().getCurrentDatabase();
    }

    /**
     * The database a statement that holds the data changes, where it may hold that database alone and share the data
     * (see {@code ScriptedLocks#aloneInDatabaseSharingData}), on an engine that keeps no write-ahead log, naming no
     * other database and no name through a variable:
     * <ul>
     *     <li>an INSERT, UPDATE, DELETE or MERGE of a session that stands in a database - and only where what it
     *     changed can be dropped for it to run again: it opens its own transaction, or stands in one whose changes
     *     are applied as it commits, and it reaches no handler that may act outside the engine, which running
     *     again would call again;</li>
     *     <li>an ALTER TASK that suspends or resumes a task of the session's database: it reads that database's part
     *     of the catalog and changes the task's state, before which it changes nothing;</li>
     *     <li>a grant of privileges to a role on a database, on a schema, or on all objects of a kind in either: it
     *     reads that database's part of the catalog, and what a role holds is kept under its own monitor, where a
     *     grant made again changes nothing.</li>
     * </ul>
     *
     * @param statement the statement
     * @param text      its text
     * @param executor  the executor running it
     * @return the database, as the catalog holds its name, or null where the statement holds all of the data
     */
    static String heldDataIn(final FrostlakeParser.StatementContext statement, final String text,
                             final QueryExecutor executor) {
        if (executor.getEngineConfig().isWalEnabled()) {
            return null;
        }
        final TransactionManager transactions = executor.getTransactionManager();
        if (transactions.inAtomicSection()
                || transactions.hasActiveTransaction()
                    && !(executor.isDeferredApply() && transactions.isLastingTransaction())) {
            return null;
        }
        final String current = executor.getCatalog().getCurrentDatabase();
        final FrostlakeParser.DmlStatementContext dml = statement.dmlStatement();
        final String database;
        if (dml != null) {
            // One that reaches a handler which may act outside the engine holds all of the data: a statement that
            // shares it is run again where it meets something held, and would call the handler again.
            database = dml.copyIntoStatement() == null && !ParallelDmlRequest.reachesHandler(executor.getCatalog(),
                text, executor.boundSessionSettings()) ? current : null;
        } else if (ScriptedStatements.suspendsOrResumesTask(statement)) {
            database = transactions.hasActiveTransaction() ? null : current;
        } else if (ScriptedStatements.grantsPrivilegesToRole(statement)) {
            database = transactions.hasActiveTransaction() ? null : grantedIn(statement, current);
        } else {
            database = null;
        }
        return database != null && namesNoOtherDatabase(text, database) ? database : null;
    }

    /**
     * The database a grant of privileges names: the database it grants on or grants all objects in, or the one of
     * the schema it grants on or grants all objects in. Null for a grant on any other object.
     */
    private static String grantedIn(final FrostlakeParser.StatementContext statement, final String current) {
        final FrostlakeParser.GrantStatementContext grant = statement.securityStatement().grantStatement();
        final FrostlakeParser.BulkScopeContext scope = grant.bulkScope();
        if (scope != null) {
            return databaseIn(nameParts(scope.referencedName()), scope.SCHEMA() != null, current);
        }
        final FrostlakeParser.ObjectTypeContext kind = grant.objectType();
        if (kind == null || grant.grantedObjectName() == null) {
            return null;
        }
        final String word = kind.getText().toUpperCase(Locale.ROOT);
        if (!"DATABASE".equals(word) && !"SCHEMA".equals(word)) {
            return null;
        }
        return databaseIn(nameParts(grant.grantedObjectName()), "SCHEMA".equals(word), current);
    }

    /** The database of a database's name, or of a schema's name of one part (the current one) or two. */
    private static String databaseIn(final List<Token> parts, final boolean schema, final String current) {
        if (parts == null) {
            return null;
        }
        if (schema) {
            return parts.size() == 1 ? current : parts.size() == 2 ? databaseOf(parts.get(0)) : null;
        }
        return parts.size() == 1 ? databaseOf(parts.get(0)) : null;
    }

    /** The parts of a name written plainly, part DOT part ..., or null for anything else. */
    private static List<Token> nameParts(final ParseTree name) {
        final List<Token> tokens = new ArrayList<Token>();
        terminals(name, tokens);
        final List<Token> parts = new ArrayList<Token>();
        for (int i = 0; i < tokens.size(); i++) {
            final Token token = tokens.get(i);
            if (i % 2 == 1 ? token.getType() != FrostlakeLexer.DOT : !isName(token)
                    || "IDENTIFIER".equalsIgnoreCase(token.getText())) {
                return null;
            }
            if (i % 2 == 0) {
                parts.add(token);
            }
        }
        return tokens.size() % 2 == 1 ? parts : null;
    }

    private static void terminals(final ParseTree tree, final List<Token> into) {
        if (tree instanceof TerminalNode) {
            into.add(((TerminalNode) tree).getSymbol());
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            terminals(tree.getChild(i), into);
        }
    }

    /** Whether a text reads no name from a variable or through IDENTIFIER( … ). */
    static boolean namesNoVariable(final String text) {
        final List<Token> spoken = spoken(text);
        for (int i = 0; i < spoken.size(); i++) {
            final int type = spoken.get(i).getType();
            if (type == FrostlakeLexer.SESSION_VAR_REF || type == FrostlakeLexer.POSITIONAL_PARAMETER) {
                return false;
            }
            if ("IDENTIFIER".equalsIgnoreCase(spoken.get(i).getText()) && i + 1 < spoken.size()
                    && spoken.get(i + 1).getType() == FrostlakeLexer.LPAREN) {
                return false;
            }
        }
        return !ParallelDmlRequest.namesByVariable(text);
    }

    /**
     * Whether every name a text writes with a database is in one database, and no name is read from a variable or
     * through IDENTIFIER( … ). A routine's body is one string to its CREATE, which reads none of the names in it.
     *
     * @param text     the statement's text
     * @param database the database, as the catalog holds its name
     * @return true when the text names no other database
     */
    static boolean namesNoOtherDatabase(final String text, final String database) {
        final List<Token> spoken = spoken(text);
        for (int i = 0; i < spoken.size(); i++) {
            final int type = spoken.get(i).getType();
            if (type == FrostlakeLexer.SESSION_VAR_REF || type == FrostlakeLexer.POSITIONAL_PARAMETER) {
                return false;
            }
            // A name given as a value, IDENTIFIER( … ), is read as the statement runs, whatever it holds.
            if ("IDENTIFIER".equalsIgnoreCase(spoken.get(i).getText()) && i + 1 < spoken.size()
                    && spoken.get(i + 1).getType() == FrostlakeLexer.LPAREN) {
                return false;
            }
            if (opensDatabaseName(spoken, i) && !databaseOf(spoken.get(i)).equals(database)) {
                return false;
            }
        }
        return !ParallelDmlRequest.namesByVariable(text);
    }

    /**
     * Shares, for the request running on this thread, the databases a statement reads by what it is written as:
     * the session's current one and each one a name of it is written with. A statement is judged, and a query
     * that holds none of the data is read, from what the catalog holds of those databases, so none of them may be
     * changing meanwhile; a database the statement comes to read some other way is shared as it is reached.
     *
     * @param text    the statement's text
     * @param current the session's current database, or null
     */
    public static void readNamed(final String text, final String current) {
        DatabaseReads.reading(current);
        for (final String named : databasesNamed(text)) {
            DatabaseReads.reading(named);
        }
    }

    /** The databases a name of a text is written with. */
    static Set<String> databasesNamed(final String text) {
        final Set<String> named = new LinkedHashSet<String>();
        final List<Token> spoken = spoken(text);
        for (int i = 0; i < spoken.size(); i++) {
            if (opensDatabaseName(spoken, i)) {
                named.add(databaseOf(spoken.get(i)));
            }
        }
        return named;
    }

    /** A text's tokens but for its comments and its spaces. */
    private static List<Token> spoken(final String text) {
        final List<Token> spoken = new ArrayList<Token>();
        for (final Token token : ReadOnlyRequest.tokens(text)) {
            if (token.getChannel() == Token.DEFAULT_CHANNEL) {
                spoken.add(token);
            }
        }
        return spoken;
    }

    /** Whether the token at a place opens a name of three parts, or of two around an empty schema. */
    private static boolean opensDatabaseName(final List<Token> spoken, final int i) {
        if (!isName(spoken.get(i)) || i > 0 && spoken.get(i - 1).getType() == FrostlakeLexer.DOT
                || i + 2 >= spoken.size() || spoken.get(i + 1).getType() != FrostlakeLexer.DOT) {
            return false;
        }
        if (spoken.get(i + 2).getType() == FrostlakeLexer.DOT) {
            return true;
        }
        return isName(spoken.get(i + 2)) && i + 4 < spoken.size()
            && spoken.get(i + 3).getType() == FrostlakeLexer.DOT && isName(spoken.get(i + 4));
    }

    /** The database a name's first part names: as written where it is quoted, folded to upper case where not. */
    private static String databaseOf(final Token part) {
        final String text = part.getText();
        if (part.getType() == FrostlakeLexer.QUOTED_IDENTIFIER && text.length() >= 2) {
            return text.substring(1, text.length() - 1).replace("\"\"", "\"");
        }
        return text.toUpperCase(Locale.ROOT);
    }

    private static boolean isName(final Token token) {
        final String text = token.getText();
        return token.getType() == FrostlakeLexer.QUOTED_IDENTIFIER
            || !text.isEmpty() && (Character.isLetter(text.charAt(0)) || text.charAt(0) == '_');
    }
}
