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

import dev.frostlake.functions.SystemFunctionNames;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.SqlCharStream;
import dev.frostlake.security.SessionSettings;

import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Whether a request only reads. One judgement serves two callers: the server, which runs a request that
 * only reads under its shared lock, and a client that asks for a request to be refused unless it only reads.
 *
 * <p>A request only reads when every statement of it is a query, an EXPLAIN, a SHOW or a DESCRIBE, and none
 * of them reaches a write another way: a sequence's NEXTVAL, however it is spelled, moves the sequence;
 * TO_QUERY may compile a CALL, and a procedure called so writes as it is written; and a few system functions
 * act on the server — they end a session or a transaction, cancel a query, set a task's return value or
 * resume its dependents. A procedure called in a FROM clause is no such way: its statements are child jobs
 * of the query and may not write (see {@link FromClauseProcedureJobs}).
 *
 * <p>The judgement is of the request's own text. What a statement reaches while it runs — the text a block
 * hands to EXECUTE IMMEDIATE, the body of a procedure — is held to the same rule as it runs, under
 * {@link #enter}: a statement that is none of the four is refused there, and so is a sequence's NEXTVAL a function's
 * body moves ({@link #requireNoSequenceMove}). The bodies the text's names stand for are followed by
 * {@link ReadOnlyBodies}, which needs the catalog.
 */
public final class ReadOnlyRequest {

    /** The tokens of the texts judged, by the text (see {@link #tokens}). */
    /** The names of the texts judged that read no session variable, by the text (see {@link #names}). */
    private static final BoundedParseCache<List<String>> NAMES =
        new BoundedParseCache<List<String>>(1024, 8192, 1L << 22);

    private static final BoundedParseCache<List<Token>> TOKENS =
        new BoundedParseCache<List<Token>>(1024, 8192, 1L << 22);


    private static final ThreadLocal<int[]> DEPTH = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };

    /** The system functions that act on the server rather than read it. */
    private static final Set<String> ACTING = Set.of("SYSTEM$ABORT_SESSION", "SYSTEM$ABORT_TRANSACTION",
        "SYSTEM$CANCEL_ALL_QUERIES", "SYSTEM$CANCEL_QUERY", "SYSTEM$PIPE_FORCE_RESUME", "SYSTEM$SET_RETURN_VALUE",
        "SYSTEM$TASK_DEPENDENTS_ENABLE", "SYSTEM$USER_TASK_CANCEL_ONGOING_EXECUTIONS");

    /** The table function that draws a sequence's next value. */
    private static final String GETNEXTVAL = "GETNEXTVAL";

    private static final String PREFIX = "Read-only request: ";

    private static final String ONLY = " Only a query, SHOW, DESCRIBE and EXPLAIN run.";

    private ReadOnlyRequest() {
    }

    /**
     * Whether a request may run beside others that read: every statement of it only reads. A text that does
     * not parse is no such request.
     *
     * @param sql the request's text
     * @return true when nothing in the text can write
     */
    public static boolean reads(final String sql) {
        try {
            return judge(sql) == null;
        } catch (final RuntimeException doesNotParse) {
            return false;
        }
    }

    /**
     * Why a request that asked to be read-only may not run.
     *
     * @param sql the request's text
     * @return the refusal, or null when the text only reads — and for a text that does not parse, which is
     *     refused for its syntax when it runs
     */
    public static String refusal(final String sql) {
        try {
            return judge(sql);
        } catch (final RuntimeException doesNotParse) {
            return null;
        }
    }

    /** A read-only request begins to run on this thread: what its statements reach is held to the rule. */
    public static void enter() {
        DEPTH.get()[0]++;
    }

    /** The read-only request has run. */
    public static void exit() {
        DEPTH.get()[0]--;
    }

    /**
     * Refuses a sequence's NEXTVAL a read-only request reaches while it runs — in a SQL function's body, which the
     * request's own text does not show — before the sequence moves; returns quietly outside such a request.
     */
    public static void requireNoSequenceMove() {
        if (DEPTH.get()[0] > 0) {
            throw new RuntimeException(PREFIX + "NEXTVAL moves a sequence.");
        }
    }

    /**
     * Whether a failure's message is a read-only request's refusal, which a body it was raised in passes on as it is.
     *
     * @param message the failure's message
     * @return whether it is one
     */
    public static boolean isRefusal(final String message) {
        return message != null && message.startsWith(PREFIX);
    }

    /**
     * Refuses a statement a read-only request reaches while it runs, when it is no reading statement;
     * returns quietly outside such a request.
     *
     * @param statement the statement about to run
     */
    static void require(final FrostlakeParser.StatementContext statement) {
        if (DEPTH.get()[0] > 0 && !runsReadOnly(statement)) {
            throw new RuntimeException(writes(statement));
        }
    }

    private static String judge(final String sql) {
        final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(sql);
        for (final FrostlakeParser.FlowChainContext chain : script.flowChain()) {
            for (final FrostlakeParser.StatementContext statement : chain.statement()) {
                if (!readsOnly(statement)) {
                    return writes(statement);
                }
            }
        }
        return tokenRefusal(sql);
    }

    /**
     * Why a text reaches a write by what it calls, whatever statement holds it: a NEXTVAL, a TO_QUERY, a system
     * function that acts on the server.
     *
     * @param sql the text
     * @return the refusal, or null when the text calls none of them
     */
    static String tokenRefusal(final String sql) {
        return tokenRefusal(sql, true);
    }

    /** Whether a token is the name TO_QUERY, bare or quoted. */
    private static boolean runsQueryText(final Token token) {
        final String text = token.getText();
        return "TO_QUERY".equalsIgnoreCase(text) || token.getType() == FrostlakeLexer.QUOTED_IDENTIFIER
            && "\"TO_QUERY\"".equalsIgnoreCase(text);
    }

    /**
     * How many times a text calls TO_QUERY.
     *
     * @param sql the text
     * @return the number of its words that are the function's name
     */
    static int queryTextCalls(final String sql) {
        int calls = 0;
        for (final Token token : tokens(sql)) {
            if (runsQueryText(token)) {
                calls++;
            }
        }
        return calls;
    }

    /**
     * Whether a text calls TO_QUERY.
     *
     * @param sql the text
     * @return true when one of its words is the function's name
     */
    static boolean runsQueryText(final String sql) {
        for (final Token token : tokens(sql)) {
            if (runsQueryText(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@link #tokenRefusal(String)} with or without a NEXTVAL, which a read that only plans looks at without moving
     * the sequence (see ExplainPlan).
     *
     * @param sql       the text
     * @param sequences whether a NEXTVAL counts
     * @return the refusal, or null when the text calls none of them
     */
    static String tokenRefusal(final String sql, final boolean sequences) {
        return tokenRefusal(sql, sequences, true);
    }

    /**
     * {@link #tokenRefusal(String, boolean)} with or without a TO_QUERY, for a statement whose TO_QUERY texts are
     * looked at as each is run (see {@link EngineDemand}).
     *
     * @param sql        the text
     * @param sequences  whether a NEXTVAL counts
     * @param queryTexts whether a TO_QUERY counts
     * @return the refusal, or null when the text calls none of them
     */
    static String tokenRefusal(final String sql, final boolean sequences, final boolean queryTexts) {
        final List<Token> tokens = tokens(sql);
        for (int i = 0; i < tokens.size(); i++) {
            final Token token = tokens.get(i);
            final int type = token.getType();
            final String text = token.getText();
            if (sequences && (GETNEXTVAL.equalsIgnoreCase(text) && opensCall(tokens, i) || type == FrostlakeLexer.NEXTVAL || type == FrostlakeLexer.QUOTED_IDENTIFIER
                    && "\"NEXTVAL\"".equalsIgnoreCase(text))) {
                return PREFIX + "NEXTVAL moves a sequence.";
            }
            if (queryTexts && runsQueryText(token)) {
                return PREFIX + "TO_QUERY may run a procedure.";
            }
            if (type == FrostlakeLexer.SYSTEM_FUNC) {
                final String name = text.toUpperCase(Locale.ROOT);
                if (ACTING.contains(name) || !SystemFunctionNames.contains(name)) {
                    return PREFIX + name + " may act on the server.";
                }
            }
        }
        return null;
    }

    /**
     * Whether a query's text changes, by what it calls, what the write-ahead log has no other record of: a TO_QUERY
     * may run a procedure, and most system functions that act on the server change its state. SYSTEM$SET_RETURN_VALUE
     * changes the running task's, which the record of the run holds.
     *
     * @param sql the text
     * @return true when it calls one of them
     */
    static boolean actsUnrecorded(final String sql) {
        for (final Token token : tokens(sql)) {
            if (runsQueryText(token)) {
                return true;
            }
            if (token.getType() == FrostlakeLexer.SYSTEM_FUNC) {
                final String name = token.getText().toUpperCase(Locale.ROOT);
                if (!"SYSTEM$SET_RETURN_VALUE".equals(name)
                        && (ACTING.contains(name) || !SystemFunctionNames.contains(name))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether the word at a place is called: the next token but for comments and spaces is a parenthesis. */
    private static boolean opensCall(final List<Token> tokens, final int at) {
        for (int i = at + 1; i < tokens.size(); i++) {
            if (tokens.get(i).getChannel() == Token.DEFAULT_CHANNEL) {
                return tokens.get(i).getType() == FrostlakeLexer.LPAREN;
            }
        }
        return false;
    }

    /**
     * The names a text holds, each as the catalog keeps it: a bare word folded to upper case, a quoted one as
     * written between its quotes, and a string that stands where a text names an object and reads as an identifier
     * reference, the way IDENTIFIER() reads it, by its last part — a session variable's value too,
     * {@code IDENTIFIER($v)}. Every word counts, keywords too,
     * since an object may carry such a name.
     *
     * @param sql     the text
     * @param session the settings of the session the text runs in, whose variables it may read, or null
     * @return the names, in the order the text holds them
     */
    static List<String> names(final String sql, final SessionSettings session) {
        // A text that reads no session variable holds the same names whoever asks: they are worked out once.
        final List<String> kept = NAMES.get(sql);
        if (kept != null) {
            return kept;
        }
        final List<String> names = new ArrayList<>();
        final List<Token> tokens = tokens(sql);
        boolean readsVariable = false;
        for (int i = 0; i < tokens.size(); i++) {
            final Token token = tokens.get(i);
            final String text = token.getText();
            if (token.getType() == FrostlakeLexer.SESSION_VAR_REF) {
                readsVariable = true;
                final Object value = session == null ? null : session.variable(text.substring(1));
                if (value instanceof String && SqlIdentifiers.isIdentifierReference((String) value)) {
                    final String[] parts = SqlIdentifiers.canonicalTextParts(((String) value).trim());
                    names.add(parts[parts.length - 1]);
                }
            } else if (token.getType() == FrostlakeLexer.QUOTED_IDENTIFIER) {
                final String[] parts = SqlIdentifiers.canonicalTextParts(text);
                names.add(parts[parts.length - 1]);
            } else if (token.getType() == FrostlakeLexer.STRING_LITERAL && text.length() >= 2) {
                if (namesAnObject(tokens, i)) {
                    final String content = text.substring(1, text.length() - 1).replace("''", "'");
                    if (SqlIdentifiers.isIdentifierReference(content)) {
                        final String[] parts = SqlIdentifiers.canonicalTextParts(content.trim());
                        names.add(parts[parts.length - 1]);
                    }
                }
            } else if (!text.isEmpty() && (Character.isLetter(text.charAt(0)) || text.charAt(0) == '_')) {
                names.add(text.toUpperCase(Locale.ROOT));
            }
        }
        if (readsVariable) {
            return names;
        }
        final List<String> read = Collections.unmodifiableList(names);
        NAMES.put(sql, read);
        return read;
    }

    /**
     * The databases a text names through a value: a name of three parts in a session variable, or in a string that
     * stands where an object is named.
     *
     * @param sql     the text
     * @param session the settings of the session the text runs in, or null
     * @return the databases' names
     */
    static Set<String> databasesInValues(final String sql, final SessionSettings session) {
        final Set<String> named = new HashSet<>();
        final List<Token> tokens = tokens(sql);
        for (int i = 0; i < tokens.size(); i++) {
            final String text = tokens.get(i).getText();
            String value = null;
            if (tokens.get(i).getType() == FrostlakeLexer.SESSION_VAR_REF) {
                final Object held = session == null ? null : session.variable(text.substring(1));
                value = held instanceof String ? (String) held : null;
            } else if (tokens.get(i).getType() == FrostlakeLexer.STRING_LITERAL && text.length() >= 2
                    && namesAnObject(tokens, i)) {
                value = text.substring(1, text.length() - 1).replace("''", "'");
            }
            if (value != null && SqlIdentifiers.isIdentifierReference(value)) {
                final String[] parts = SqlIdentifiers.canonicalTextParts(value.trim());
                if (parts.length == 3) {
                    named.add(parts[0]);
                }
            }
        }
        return named;
    }

    /**
     * Whether the string literal at {@code at} stands where a text names an object: the argument of IDENTIFIER() or
     * of TABLE(), or the value of a named argument ({@code STREAM => 's'}, {@code TASK_NAME => 't'}). A string
     * anywhere else is a value - a loader's name written into a log row is no call of the loader.
     */
    private static boolean namesAnObject(final List<Token> tokens, final int at) {
        final int before = previous(tokens, at);
        if (before < 0) {
            return false;
        }
        if (tokens.get(before).getType() == FrostlakeLexer.ARROW) {
            return true;
        }
        if (tokens.get(before).getType() != FrostlakeLexer.LPAREN) {
            return false;
        }
        final int opener = previous(tokens, before);
        return opener >= 0 && (tokens.get(opener).getType() == FrostlakeLexer.TABLE
            || "IDENTIFIER".equalsIgnoreCase(tokens.get(opener).getText())
            || "\"IDENTIFIER\"".equalsIgnoreCase(tokens.get(opener).getText()));
    }

    /** The token before {@code at} that the parser reads, or -1. */
    private static int previous(final List<Token> tokens, final int at) {
        for (int i = at - 1; i >= 0; i--) {
            if (tokens.get(i).getChannel() == Token.DEFAULT_CHANNEL) {
                return i;
            }
        }
        return -1;
    }

    static List<Token> tokens(final String sql) {
        // A statement of a procedure and a body one of its names stands for are judged over and over, by every
        // session that runs them: their tokens are read once. The list is only read.
        final List<Token> kept = TOKENS.get(sql);
        if (kept != null) {
            return kept;
        }
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(sql));
        lexer.removeErrorListeners();
        final CommonTokenStream stream = new CommonTokenStream(lexer);
        stream.fill();
        final List<Token> read = Collections.unmodifiableList(new ArrayList<Token>(stream.getTokens()));
        TOKENS.put(sql, read);
        return read;
    }

    /** A query (SELECT / WITH, however wrapped), EXPLAIN, SHOW or DESCRIBE — nothing else reads only. */
    private static boolean readsOnly(final FrostlakeParser.StatementContext statement) {
        if (statement.queryStatement() != null || statement.explainStatement() != null) {
            return true;
        }
        final int first = statement.getStart().getType();
        return first == FrostlakeParser.SHOW || first == FrostlakeParser.DESCRIBE || first == FrostlakeParser.DESC;
    }

    /**
     * What a read-only request may reach while it runs: a reading statement, and the scripting that carries
     * one — a CALL, a block, an EXECUTE IMMEDIATE — whose own statements are judged as they run.
     */
    private static boolean runsReadOnly(final FrostlakeParser.StatementContext statement) {
        return readsOnly(statement) || statement.proceduralStatement() != null;
    }

    private static String writes(final FrostlakeParser.StatementContext statement) {
        return PREFIX + "a statement that begins with " + statement.getStart().getText().toUpperCase(Locale.ROOT)
            + " may write." + ONLY;
    }
}
