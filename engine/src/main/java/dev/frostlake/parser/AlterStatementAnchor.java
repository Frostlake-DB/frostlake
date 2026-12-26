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

package dev.frostlake.parser;

import org.antlr.v4.runtime.BufferedTokenStream;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;
import org.antlr.v4.runtime.misc.IntervalSet;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Where live refuses a fault in an ALTER statement, or in whatever runs straight on from one without a semicolon,
 * for the kinds whose statement live's parser gives up on further back than the token that failed (all
 * live-verified):
 *
 * <pre>
 *   ALTER TABLE t1 RENAME TO             'RENAME' at 15       every fault after the RENAME of a table, a view, a
 *   ALTER TABLE t1 RENAME COLUMN a       'RENAME' at 15       materialized view, a schema, a database, a
 *   ALTER TABLE t1 RENAME TO t3 x        'RENAME' at 15       warehouse, a user, a tag, a stage, a masking or a
 *                                                            row access policy names the RENAME
 *   ALTER SEQUENCE s1 RENAME TO;         'TO' at 25           a sequence's names the TO, then the first word
 *   ALTER SEQUENCE s1 RENAME TO x y      'TO', then 'x'       after it unless an '=' follows that word:
 *   ALTER SEQUENCE s1 RENAME TO 'x' y    'TO', then 'y'       anything else is passed over, a reserved word
 *   ALTER SEQUENCE s1 RENAME TO x = 1    'TO' alone           (SET, TO) too
 *   ALTER DYNAMIC TABLE d RENAME TO x y  'TO' at 30           a dynamic table's names the TO too, and nothing after
 *   ALTER ROLE r RENAME                  'ROLE', then 'r'     any fault at all in a role's, a stream's or a file
 *   ALTER FILE FORMAT ff SET             'FILE', 'FORMAT'     format's statement names its kind, then the token
 *   ALTER STREAM st SET COMMENT = 'x' x  'STREAM', then 'st'  after it
 *   ALTER MASKING POLICY mp UNSET        'UNSET' at 24        a policy's UNSET names the UNSET for any fault in
 *   ALTER MASKING POLICY mp SET COMMENT  'COMMENT' at 28      its list, a SET the first word after it for any
 *   ALTER MASKING POLICY mp SET TAG x    'TAG' at 28          fault in its TAG or property list — the word after
 *   ALTER MASKING POLICY mp SET BODY = 1 '=' at 33            BODY when that is no arrow — and a fault in a new
 *   … SET BODY -> val COMMENT = 'x'      'COMMENT' at 40      body stays where it falls, up to the first token
 *                                                            after the body, which nothing may follow
 *   ALTER USER u SET EMAIL = 'x' 'y'     'EMAIL' at 17        a user's SET or UNSET names the first word after it
 *   ALTER USER u UNSET EMAIL COMMENT     'EMAIL' at 19        for any fault in its property list
 *   ALTER USER SET QUERY_TAG = 5 x       'SET' at 11          written without a name, the user's SET names itself
 *   ALTER ACCOUNT SET QUERY_TAG = 5 x    'QUERY_TAG' at 18    the account's SET names the first token after it:
 *   ALTER ACCOUNT SET , QUERY_TAG = 5    ',' at 18            a name, a comma, or the end of input
 *   ALTER EVENT TABLE e SET COMMENT =    'TABLE' at 12        any fault in an event table's statement names its
 *                                                            TABLE alone (see AlterEventLines)
 * </pre>
 *
 * <p>A whole statement run in after a complete ALTER of these kinds is such a fault too, whatever statement its word
 * opens: {@code ALTER FILE FORMAT ff SET COMMENT = 'y' SET SKIP_HEADER = 1} names FILE and FORMAT, as {@code … SELECT
 * 1} and {@code … UNSET COMMENT} do (see {@link #runInRefusal}).
 *
 * <p>Nothing more of the statement is reported after these lines. A sequence's RENAME followed by any word but TO
 * is refused at that word, as this parser already does.
 */
public final class AlterStatementAnchor {

    /** The most lines a fault after a tag list is told in. */
    private static final int MOST_TAG_LINES = 3;

    private static final IntervalSet WORDS =
        FrostlakeParser._ATN.nextTokens(FrostlakeParser._ATN.ruleToStartState[FrostlakeParser.RULE_identifier]);

    private AlterStatementAnchor() {
    }

    /**
     * The tokens live reports for a fault inside an ALTER statement, or straight after a complete one: the refused
     * token first, then the token of the line live stacks after it, if any.
     *
     * @param recognizer the parser that met the fault
     * @param reported the token the fault is currently reported at
     * @return the tokens, or null when the fault is no such case
     */
    static List<Token> refusal(final Recognizer<?, ?> recognizer, final Token reported) {
        if (!(recognizer instanceof Parser)) {
            return null;
        }
        final Parser parser = (Parser) recognizer;
        FrostlakeParser.AlterStatementContext alter = null;
        for (ParserRuleContext context = parser.getContext(); context != null && alter == null;
                context = context.getParent()) {
            if (context instanceof FrostlakeParser.AlterStatementContext) {
                alter = (FrostlakeParser.AlterStatementContext) context;
            }
        }
        final Token attachment = alter == null ? networkPolicyFault(parser.getInputStream(), reported) : null;
        if (attachment != null) {
            final List<Token> named = new ArrayList<>();
            named.add(attachment);
            return named;
        }
        boolean after = false;
        if (alter == null) {
            final FrostlakeParser.StatementContext runOn = UnseparatedStatementOpener.runOnStatement(parser, reported);
            if (runOn == null || runOn.ddlStatement() == null || runOn.ddlStatement().alterStatement() == null) {
                return null;
            }
            alter = runOn.ddlStatement().alterStatement();
            after = true;
        }
        return linesOf(alter, parser.getInputStream(), reported, after);
    }

    /**
     * The tokens live reports where a statement opens straight after a complete ALTER with no semicolon between
     * them, at the word the statement opens with: for the kinds this class covers, the whole statement run in is
     * the fault that ALTER's statement is given up at, whatever it is — {@code ALTER FILE FORMAT ff SET COMMENT =
     * 'y' SET SKIP_HEADER = 1} names FILE and FORMAT, {@code ALTER STREAM st SET COMMENT = 'y' SELECT 1} STREAM and
     * st, {@code ALTER MASKING POLICY mp SET COMMENT = 'y' SET COMMENT = 'z'} the first COMMENT (live-verified).
     *
     * @param statement the complete statement before the missing separator
     * @param stream the token stream
     * @param word the first token of the statement run in
     * @return the tokens, or null when the statement before is no such ALTER
     */
    static List<Token> runInRefusal(final FrostlakeParser.StatementContext statement, final TokenStream stream,
                                    final Token word) {
        if (statement == null || statement.ddlStatement() == null
                || statement.ddlStatement().alterStatement() == null) {
            return null;
        }
        final FrostlakeParser.AlterStatementContext alter = statement.ddlStatement().alterStatement();
        if (alter.schemaAction() != null && alter.schemaAction().tagSet() != null) {
            // ALTER SCHEMA s SET TAG t = 'a' SELECT 1 names the TAG, then the tag (live-verified).
            final FrostlakeParser.TagSetContext tags = alter.schemaAction().tagSet();
            final List<Token> lines = new ArrayList<>();
            lines.add(tags.TAG().getSymbol());
            lines.add(tags.tagAssign(0).getStart());
            return lines;
        }
        return linesOf(alter, stream, word, true);
    }

    /**
     * The tokens live reports for a fault at {@code reported} in an ALTER statement, or straight after it when
     * {@code after} holds; null when the fault is no case of this class.
     */
    private static List<Token> linesOf(final FrostlakeParser.AlterStatementContext alter, final TokenStream stream,
                                       final Token reported, final boolean after) {
        final List<Token> lines = new ArrayList<>();
        if (alter.EVENT() != null && alter.TABLE() != null) {
            lines.add(alter.TABLE().getSymbol());
            return lines;
        }
        final List<Token> tagged = tagListFault(alter, stream, reported);
        if (tagged != null) {
            return tagged;
        }
        final Token untagged = modelTagUnset(alter, reported);
        if (untagged != null) {
            lines.add(untagged);
            return lines;
        }
        final TerminalNode kind = alter.ROLE() != null ? alter.ROLE()
            : alter.STREAM() != null ? alter.STREAM() : alter.FILE();
        if (kind != null) {
            final Token next = nextSpoken(stream, kind.getSymbol().getTokenIndex());
            lines.add(kind.getSymbol());
            if (next != null) {
                lines.add(next);
            }
            return lines;
        }
        final Token releaseTail = after ? afterReleaseLabel(alter, stream) : null;
        if (releaseTail != null) {
            lines.add(releaseTail);
            return lines;
        }
        final Token policyWord = after && alter.policyAction() != null && alter.policyAction().BODY() != null
            ? nextSpoken(stream, alter.getStop().getTokenIndex()) : policyListFault(alter, stream, reported);
        if (policyWord != null) {
            lines.add(policyWord);
            return lines;
        }
        final Token userWord = userListFault(alter, stream, reported);
        if (userWord != null) {
            lines.add(userWord);
            return lines;
        }
        final Token accountWord = accountListFault(alter, stream, reported);
        if (accountWord != null) {
            lines.add(accountWord);
            return lines;
        }
        final Token rename = renameStart(alter);
        if (rename == null || rename.getTokenIndex() > reported.getTokenIndex()) {
            return null;
        }
        if (refusedAtRename(alter)) {
            lines.add(rename);
            return lines;
        }
        final boolean dynamicTable = alter.DYNAMIC() != null && alter.TABLE() != null;
        if (alter.SEQUENCE() != null || dynamicTable) {
            final Token to = nextSpoken(stream, rename.getTokenIndex());
            if (to != null && to.getType() == FrostlakeLexer.TO && to.getTokenIndex() < reported.getTokenIndex()) {
                lines.add(to);
                final Token word = dynamicTable ? null : wordAfter(stream, to);
                if (word != null) {
                    lines.add(word);
                }
                return lines;
            }
        }
        return null;
    }

    /**
     * The tokens live reports for a fault after the complete tag list of a warehouse's SET TAG, or of a kind this
     * engine does not model, or null for any other fault (all live-verified). Most such kinds refuse the token after
     * the list where it stands: {@code ALTER APPLICATION PACKAGE p SET TAG t = 'v' COMMENT = 'c'} is the COMMENT. A
     * model, a git repository and a warehouse read the TAG as a property's name: they refuse the tag's name, where
     * that property's '=' belongs, and a qualified name's '=' after it; then they read the list on, and the properties
     * after it:
     *
     * <pre>
     *   ALTER MODEL m SET TAG t = 'v' COMMENT = 'c'     't'
     *   ALTER MODEL m SET TAG t = 'v' x                 't', then the end of input where x's '=' belongs
     *   ALTER MODEL m SET TAG t = 'v' COMMENT           't', then the COMMENT, which opens no property
     *   ALTER MODEL m SET TAG db.s.t = 'v' x            'db', then the '=' after the name
     *   ALTER WAREHOUSE w SET TAG t = 'v' x y           't', 'y', then the end of input after y
     * </pre>
     *
     * <p>A warehouse reads any word as a property's name, and a word refused where an '=' belongs as the next one's.
     */
    private static List<Token> tagListFault(final FrostlakeParser.AlterStatementContext alter, final TokenStream stream,
                                            final Token reported) {
        final FrostlakeParser.TagSetContext tags = alter.unmodelledAlterAction() != null
            ? alter.unmodelledAlterAction().tagSet()
            : alter.warehouseAction() != null ? alter.warehouseAction().tagSet() : null;
        final FrostlakeParser.UnmodelledCommentKindContext kind = alter.unmodelledCommentKind();
        if (tags == null || tags.exception != null || tags.getStop() == null || kind != null && kind.SEMANTIC() != null
                || reported.getTokenIndex() <= tags.getStop().getTokenIndex()) {
            return null;
        }
        if (stream instanceof BufferedTokenStream) {
            ((BufferedTokenStream) stream).fill();
        }
        final Token after = nextSpoken(stream, tags.getStop().getTokenIndex());
        if (after == null || after.getType() == Token.EOF || after.getType() == FrostlakeLexer.SEMI) {
            return null;
        }
        final List<Token> lines = new ArrayList<>();
        final boolean warehouse = alter.warehouseAction() != null;
        if (!warehouse && (kind == null || kind.GIT() == null && !UnmodelledKindWords.is(kind.model, "MODEL"))) {
            lines.add(after);
            return lines;
        }
        final FrostlakeParser.TagAssignContext first = tags.tagAssign(0);
        lines.add(first.getStart());
        if (first.qualifiedName().getStart() != first.qualifiedName().getStop()) {
            lines.add(first.EQ().getSymbol());
            return lines;
        }
        Token word = after;
        while (lines.size() < MOST_TAG_LINES && word != null && word.getType() != Token.EOF
                && word.getType() != FrostlakeLexer.SEMI) {
            final Token next = nextSpoken(stream, word.getTokenIndex());
            if (next != null && next.getType() == FrostlakeLexer.EQ) {
                final Token value = nextSpoken(stream, next.getTokenIndex());
                if (value == null || value.getType() == Token.EOF || value.getType() == FrostlakeLexer.SEMI) {
                    return lines;
                }
                word = nextSpoken(stream, value.getTokenIndex());
                if (word != null && word.getType() == FrostlakeLexer.COMMA) {
                    word = nextSpoken(stream, word.getTokenIndex());
                }
            } else if (next != null && (warehouse ? UnseparatedStatementOpener.namesProperty(word)
                    : word.getType() == FrostlakeLexer.IDENTIFIER || word.getType() == FrostlakeLexer.QUOTED_IDENTIFIER)) {
                lines.add(next);
                word = warehouse ? next : null;
            } else {
                lines.add(word);
                word = null;
            }
        }
        return lines;
    }

    /**
     * The word written after a package version's complete label, or null: {@code ALTER APPLICATION PACKAGE x ADD
     * VERSION v USING '@s/p' LABEL = 'l' junk} is refused at the word (live-verified).
     */
    private static Token afterReleaseLabel(final FrostlakeParser.AlterStatementContext alter, final TokenStream stream) {
        final FrostlakeParser.ApplicationPackageReleaseContext release = alter.applicationPackageRelease();
        return release == null || release.releaseLabel() == null || release.releaseLabel().STRING_LITERAL() == null ? null
            : nextSpoken(stream, release.releaseLabel().getStop().getTokenIndex());
    }

    /**
     * The first name of a model's UNSET TAG list where a fault follows the list, or null: the TAG reads as a
     * property's name there as it does after a SET, so {@code ALTER MODEL m UNSET TAG t COMMENT} is refused at the
     * tag (live-verified).
     */
    private static Token modelTagUnset(final FrostlakeParser.AlterStatementContext alter, final Token reported) {
        final FrostlakeParser.TagUnsetContext tags =
            alter.unmodelledAlterAction() == null ? null : alter.unmodelledAlterAction().tagUnset();
        return tags == null || tags.exception != null || tags.qualifiedName().isEmpty() || tags.getStop() == null
            || alter.unmodelledCommentKind() == null
            || !UnmodelledKindWords.is(alter.unmodelledCommentKind().model, "MODEL")
            || reported.getTokenIndex() <= tags.getStop().getTokenIndex() ? null : tags.qualifiedName(0).getStart();
    }

    /** The RENAME a statement's action opens with, or null when its action is another. */
    private static Token renameStart(final FrostlakeParser.AlterStatementContext alter) {
        for (int i = 0; i < alter.getChildCount(); i++) {
            final ParseTree child = alter.getChild(i);
            if (!(child instanceof ParserRuleContext) || child instanceof FrostlakeParser.If_existsContext
                    || child instanceof FrostlakeParser.QualifiedNameContext
                    || child instanceof FrostlakeParser.ObjectNameContext
                    || child instanceof FrostlakeParser.ContainerNameContext
                    || child instanceof FrostlakeParser.OpenedIdentifierReferenceContext
                    || child instanceof FrostlakeParser.IdentifierContext) {
                continue;
            }
            final Token start = ((ParserRuleContext) child).getStart();
            return start != null && start.getType() == FrostlakeLexer.RENAME ? start : null;
        }
        return null;
    }

    /** Whether live names the RENAME itself for a fault after it: the kinds whose rename it reads as one piece. */
    private static boolean refusedAtRename(final FrostlakeParser.AlterStatementContext alter) {
        return alter.TABLE() != null && alter.DYNAMIC() == null
            || alter.VIEW() != null
            || alter.SCHEMA() != null
            || alter.DATABASE() != null
            || alter.WAREHOUSE() != null
            || alter.USER() != null
            || alter.TAG() != null
            || alter.STAGE() != null
            || alter.policyAction() != null;
    }

    /**
     * The word live refuses a fault in a policy's UNSET list, TAG list or property list at, or null when the fault
     * lies elsewhere: a RENAME and a new body read on as the other kinds do.
     */
    private static Token policyListFault(final FrostlakeParser.AlterStatementContext alter, final TokenStream stream,
                                         final Token reported) {
        final FrostlakeParser.PolicyActionContext action = alter.policyAction();
        if (action == null || action.getStart() == null
                || action.getStart().getTokenIndex() > reported.getTokenIndex()) {
            return null;
        }
        final Token verb = action.getStart();
        if (verb.getType() == FrostlakeLexer.UNSET) {
            return verb;
        }
        if (verb.getType() != FrostlakeLexer.SET) {
            return null;
        }
        final Token first = nextSpoken(stream, verb.getTokenIndex());
        if (first == null || first.getType() != FrostlakeLexer.BODY) {
            return first;
        }
        final Token second = nextSpoken(stream, first.getTokenIndex());
        return second == null || second.getType() == FrostlakeLexer.THIN_ARROW ? null : second;
    }

    /**
     * The word live refuses a fault in a user's SET or UNSET property list at: the first word after the SET or the
     * UNSET, whichever property the fault lies in — {@code ALTER USER u SET EMAIL = 'x' DAYS_TO_EXPIRY} is refused at
     * EMAIL — or null when the fault lies elsewhere or the SET opens a TAG list.
     */
    private static Token userListFault(final FrostlakeParser.AlterStatementContext alter, final TokenStream stream,
                                       final Token reported) {
        final FrostlakeParser.UserActionContext action = alter.userAction();
        if (alter.USER() == null || action == null || action.getStart() == null
                || action.getStart().getTokenIndex() > reported.getTokenIndex()) {
            return null;
        }
        final Token verb = action.getStart();
        if (verb.getType() != FrostlakeLexer.SET && verb.getType() != FrostlakeLexer.UNSET) {
            return null;
        }
        // Written without a name the statement alters the session's own user, and its SET is what is refused.
        if (verb.getType() == FrostlakeLexer.SET && alter.identifier() == null && alter.if_exists() == null) {
            return verb;
        }
        final Token first = nextSpoken(stream, verb.getTokenIndex());
        return first == null || first.getType() == FrostlakeLexer.TAG ? null : first;
    }

    /**
     * The NETWORK_POLICY a fault in a user's attachment of a network policy is refused at. The attachment is the
     * first word of the user's SET or UNSET list as a property is, so a fault after it names it —
     * {@code ALTER USER u SET NETWORK_POLICY =} and {@code ALTER USER u UNSET NETWORK_POLICY COMMENT} both name
     * NETWORK_POLICY (live-verified). Null when the fault lies in no such statement.
     */
    private static Token networkPolicyFault(final TokenStream stream, final Token reported) {
        final List<Token> spoken = new ArrayList<>();
        for (int i = reported.getTokenIndex() - 1; i >= 0; i--) {
            final Token token = stream.get(i);
            if (token.getChannel() != Token.DEFAULT_CHANNEL) {
                continue;
            }
            if (token.getType() == FrostlakeLexer.SEMI) {
                break;
            }
            spoken.add(0, token);
        }
        if (spoken.size() < 5 || spoken.get(0).getType() != FrostlakeLexer.ALTER
                || spoken.get(1).getType() != FrostlakeLexer.USER) {
            return null;
        }
        final int name = spoken.get(2).getType() == FrostlakeLexer.IF
            && spoken.get(3).getType() == FrostlakeLexer.EXISTS ? 4 : 2;
        if (spoken.size() <= name + 2) {
            return null;
        }
        final int verb = spoken.get(name + 1).getType();
        final Token word = spoken.get(name + 2);
        return (verb == FrostlakeLexer.SET || verb == FrostlakeLexer.UNSET)
            && word.getType() == FrostlakeLexer.NETWORK_POLICY ? word : null;
    }

    /**
     * The token live refuses a fault in the account's SET list at: the first one after the SET, whichever
     * assignment the fault lies in, or null when the fault lies elsewhere.
     */
    private static Token accountListFault(final FrostlakeParser.AlterStatementContext alter, final TokenStream stream,
                                          final Token reported) {
        if (alter.ACCOUNT() != null && alter.alteredAccount() != null && alter.alteredAccount().getStop() != null) {
            // A named account's statement is given up at the SET or the UNSET after the name, whatever the fault
            // in the list or the tags it opens (live-verified).
            final Token verb = nextSpoken(stream, alter.alteredAccount().getStop().getTokenIndex());
            return verb != null && (verb.getType() == FrostlakeLexer.SET || verb.getType() == FrostlakeLexer.UNSET)
                && verb.getTokenIndex() < reported.getTokenIndex() ? verb : null;
        }
        final FrostlakeParser.SessionActionContext action = alter.sessionAction();
        // The account's SET opens a list of parameters or of tags, and a fault in either names what follows it.
        if (alter.ACCOUNT() == null) {
            return null;
        }
        final Token opened = action != null ? action.getStart()
            : alter.tagSet() != null ? alter.tagSet().getStart()
            : alter.tagUnset() != null ? alter.tagUnset().getStart() : null;
        // A list the parse gave up before it entered is still the one the word after ACCOUNT — or after an IF
        // EXISTS that forgives nothing — opens.
        final Token after = alter.if_exists() == null ? alter.ACCOUNT().getSymbol() : alter.if_exists().getStop();
        final Token verb = opened != null ? opened : after == null ? null : nextSpoken(stream, after.getTokenIndex());
        if (verb == null || verb.getTokenIndex() > reported.getTokenIndex()) {
            return null;
        }
        final Token first = nextSpoken(stream, verb.getTokenIndex());
        if (verb.getType() == FrostlakeLexer.UNSET) {
            // An UNSET names what follows it only where that is the word TAG: its list of tags.
            return first != null && first.getType() == FrostlakeLexer.TAG ? first : null;
        }
        if (verb.getType() != FrostlakeLexer.SET) {
            return null;
        }
        // After an IF EXISTS with no name a list of tags cannot stand: the SET itself is refused.
        return alter.if_exists() != null && first != null && first.getType() == FrostlakeLexer.TAG ? verb : first;
    }

    /** The next default-channel token after token index {@code after}, or null past the end. */
    /**
     * The word a sequence's refused RENAME TO is refused at next: the first word after the TO within its statement,
     * anything else passed over, unless an '=' follows that word; null when there is none.
     */
    private static Token wordAfter(final TokenStream stream, final Token to) {
        if (stream instanceof BufferedTokenStream) {
            ((BufferedTokenStream) stream).fill();
        }
        for (Token token = nextSpoken(stream, to.getTokenIndex()); token != null && token.getType() != Token.EOF
                && token.getType() != FrostlakeLexer.SEMI; token = nextSpoken(stream, token.getTokenIndex())) {
            if (WORDS.contains(token.getType())) {
                final Token next = nextSpoken(stream, token.getTokenIndex());
                return next != null && next.getType() == FrostlakeLexer.EQ ? null : token;
            }
        }
        return null;
    }

    private static Token nextSpoken(final TokenStream stream, final int after) {
        for (int i = after + 1; i < stream.size(); i++) {
            if (stream.get(i).getChannel() == Token.DEFAULT_CHANNEL) {
                return stream.get(i);
            }
        }
        return null;
    }
}
