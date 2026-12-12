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

import dev.frostlake.executor.expressions.BindVariableExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.security.SessionSettings;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.List;

/**
 * The texts a statement's TO_QUERY calls run, where they are known as the statement begins: a call in a FROM
 * clause handed nothing but a string, or a variable of the running block that holds one. A DML statement whose
 * calls are all such, and whose texts are each a query that reads nothing but tables' rows, is computed beside
 * other sessions' statements as one that names those tables itself; the texts are held to what was judged as
 * each is run (see {@link EngineDemand}).
 */
final class QueryTextCalls {

    private QueryTextCalls() {
    }

    /**
     * The texts a statement's TO_QUERY calls are handed.
     *
     * @param statement the statement
     * @param executor  the executor that runs it
     * @return the texts, one for each call, or null where a call's text is not known before it runs
     */
    static List<String> texts(final FrostlakeParser.StatementContext statement, final QueryExecutor executor) {
        final List<String> texts = new ArrayList<String>();
        if (!collect(statement, executor, texts)) {
            return null;
        }
        // A call anywhere else - in an expression, in a text not handed alone - is one whose text is not known.
        return texts.size() == ReadOnlyRequest.queryTextCalls(ParseTreeText.getOriginalText(statement))
            ? texts : null;
    }

    /**
     * Whether a DML statement that calls TO_QUERY reads nothing but tables' rows, through its own names and
     * through the texts its calls run.
     *
     * @param statement the statement
     * @param text      its text
     * @param executor  the executor that runs it
     * @return true when the statement may compute beside others
     */
    static boolean reachRowsOnly(final FrostlakeParser.StatementContext statement, final String text,
                                 final QueryExecutor executor) {
        final FrostlakeParser.DmlStatementContext dml = statement.dmlStatement();
        if (dml == null || !ReadOnlyRequest.runsQueryText(text) || executor.getEngineConfig().isWalEnabled()
                || ReadOnlyRequest.tokenRefusal(text, false, false) != null
                || ParallelDmlRequest.readsBesideRows(text)) {
            return false;
        }
        final Catalog catalog = executor.getCatalog();
        final SessionSettings session = executor.boundSessionSettings();
        if (!ParallelDmlRequest.reachesRowsOnly(catalog, text, session)) {
            return false;
        }
        final List<String> texts = texts(statement, executor);
        if (texts == null) {
            return false;
        }
        for (final String handed : texts) {
            final String query;
            try {
                query = ToQueryText.requireQuery(handed);
            } catch (final RuntimeException refused) {
                return false;
            }
            if (query == null) {
                // A CALL.
                return false;
            }
            // Judged from what the catalog holds of the databases the text names: the request shares them.
            DatabaseLocalStatements.readNamed(query, catalog.getCurrentDatabase());
            if (ReadOnlyRequest.tokenRefusal(query, false) != null || ParallelDmlRequest.readsBesideRows(query)
                    || !ParallelDmlRequest.reachesRowsOnly(catalog, query, session)) {
                return false;
            }
        }
        return true;
    }

    private static boolean collect(final ParseTree tree, final QueryExecutor executor, final List<String> texts) {
        if (tree instanceof FrostlakeParser.TableSourceContext) {
            final ParserRuleContext handed = handed((FrostlakeParser.TableSourceContext) tree);
            if (handed != null) {
                final String text = held(handed, executor);
                if (text == null) {
                    return false;
                }
                texts.add(text);
                return true;
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            if (!collect(tree.getChild(i), executor, texts)) {
                return false;
            }
        }
        return true;
    }

    /**
     * What a FROM item that is a TO_QUERY call is handed as its text, first or by its SQL name, with nothing
     * else; null for any other FROM item.
     *
     * @param source the FROM item
     * @return the expression that gives the text, or null
     */
    static ParserRuleContext handed(final FrostlakeParser.TableSourceContext source) {
        if (source.tableFunctionExpr() != null) {
            if (!"TO_QUERY".equals(PlanBuilder.calledName(source))) {
                return null;
            }
            final FrostlakeParser.TableFunctionExprContext call = source.tableFunctionExpr();
            ParserRuleContext text = call.expression().isEmpty() ? null : call.expression(0);
            for (final FrostlakeParser.NamedArgumentContext argument : call.namedArgument()) {
                if (!"SQL".equalsIgnoreCase(argument.variableName().getText())) {
                    return null;
                }
                text = argument.expression();
            }
            return text;
        }
        if (source.TABLE() != null && source.expression() != null) {
            // TABLE(TO_QUERY('…')) with its text alone reads as a call within an expression.
            final FrostlakeParser.FunctionCallExprContext call = PlanBuilder.onlyCall(source.expression());
            if (call == null || call.functionName() == null
                    || !"TO_QUERY".equalsIgnoreCase(call.functionName().getText()) || call.functionArgList() == null
                    || call.functionArgList().functionArg().size() != 1) {
                return null;
            }
            return call.functionArgList().functionArg(0).booleanExpr();
        }
        return null;
    }

    /** The string an expression is, written out or held by a variable of the running block; null otherwise. */
    private static String held(final ParserRuleContext handed, final QueryExecutor executor) {
        final Expression parsed;
        try {
            parsed = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(handed));
        } catch (final RuntimeException unreadable) {
            return null;
        }
        if (parsed instanceof LiteralExpression) {
            final Object value = ((LiteralExpression) parsed).getValue();
            return value instanceof String ? (String) value : null;
        }
        if (parsed instanceof BindVariableExpression) {
            final ProceduralExecutor block = executor.getProceduralExecutor();
            final String key = ((BindVariableExpression) parsed).getVariableKey();
            if (block == null || key == null || !block.hasVariable(key)) {
                return null;
            }
            final Object value = block.getVariable(key);
            return value instanceof String ? (String) value : null;
        }
        return null;
    }
}
