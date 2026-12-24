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

package dev.frostlake.executor.copy;

import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlStringLiterals;
import dev.frostlake.parser.FrostlakeParser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.List;
import java.util.Locale;

/**
 * The row-streaming source of a pipe's load: {@code COPY INTO t FROM (SELECT … FROM TABLE(DATA_SOURCE(TYPE =>
 * 'STREAMING')))}. Such a pipe reads no stage; its projection is applied to the rows a streaming client sends, and
 * no client sends any here, so the pipe is kept as its definition and loads nothing. The source is at home in a
 * pipe's definition only: a load run as a statement has no stream of rows to read and is refused.
 */
public final class StreamingDataSource {
    /** The table function that names a streaming source. */
    public static final String FUNCTION = "DATA_SOURCE";
    private static final String TYPE_ARGUMENT = "TYPE";
    private static final String STREAMING = "STREAMING";

    private StreamingDataSource() {
    }

    /**
     * The streaming source a load reads.
     *
     * @param copy the load, or null
     * @return the source its FROM names, or null when it reads a stage, a location or nothing
     */
    public static FrostlakeParser.StreamingDataSourceContext of(final FrostlakeParser.CopyIntoStatementContext copy) {
        if (copy == null) {
            return null;
        }
        FrostlakeParser.StreamingDataSourceContext source = null;
        for (final FrostlakeParser.CopyIntoTableClauseContext clause : copy.copyIntoTableClause()) {
            if (clause.FROM() != null && clause.copySource() != null) {
                final FrostlakeParser.CopyTransformationContext transformation =
                    clause.copySource().copyTransformation();
                source = transformation == null ? null : transformation.streamingDataSource();
            }
        }
        return source;
    }

    /**
     * The first load statement in a parsed text, looked for depth first.
     *
     * @param tree the parsed text
     * @return the load, or null when the text holds none
     */
    public static FrostlakeParser.CopyIntoStatementContext loadIn(final ParseTree tree) {
        if (tree instanceof FrostlakeParser.CopyIntoStatementContext) {
            return (FrostlakeParser.CopyIntoStatementContext) tree;
        }
        if (tree == null) {
            return null;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            final FrostlakeParser.CopyIntoStatementContext found = loadIn(tree.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Refuses a source that is not the streaming one: another function's name, or arguments other than the single
     * {@code TYPE => 'STREAMING'}. The type's text is read in any case.
     *
     * @param source the source as written
     */
    public static void require(final FrostlakeParser.StreamingDataSourceContext source) {
        final String function = ParseTreeText.getIdentifier(source.identifier()).toUpperCase(Locale.ROOT);
        if (!FUNCTION.equals(function)) {
            throw new RuntimeException(SqlCompilationError.of("Unknown table function " + function));
        }
        if (!isStreamingType(source.namedArgument())) {
            throw new RuntimeException(SqlCompilationError.of(
                "Invalid arguments for table function " + FUNCTION + ": TYPE => 'STREAMING' is expected"));
        }
    }

    /**
     * Whether a call's arguments are the streaming source's: the single {@code TYPE => 'STREAMING'}, the type's
     * text read in any case.
     *
     * @param arguments the arguments as written
     * @return whether they name the streaming source
     */
    public static boolean isStreamingType(final List<FrostlakeParser.NamedArgumentContext> arguments) {
        if (arguments == null || arguments.size() != 1) {
            return false;
        }
        final FrostlakeParser.NamedArgumentContext argument = arguments.get(0);
        final String name = ParseTreeText.getIdentifier(argument.variableName()).toUpperCase(Locale.ROOT);
        final String type = textValue(argument.expression());
        return TYPE_ARGUMENT.equals(name) && type != null && STREAMING.equalsIgnoreCase(type);
    }

    /**
     * Refuses a load that reads the streaming source as a statement of its own.
     *
     * @param source the source as written
     */
    public static void refuseOutsidePipe(final FrostlakeParser.StreamingDataSourceContext source) {
        require(source);
        throw new RuntimeException(SqlCompilationError.of(
            "Table function " + FUNCTION + " is supported only in the COPY statement of a pipe definition."));
    }

    /** The text a value written as one string literal holds; null for any other value. */
    private static String textValue(final ParserRuleContext value) {
        if (value == null || value.getStart() == null || value.getStart() != value.getStop()) {
            return null;
        }
        final Token literal = value.getStart();
        if (literal.getType() != FrostlakeParser.STRING_LITERAL) {
            return null;
        }
        return SqlStringLiterals.decode(literal.getText());
    }
}
