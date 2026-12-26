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

package dev.frostlake.executor.commands;

import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.executor.SqlStringLiterals;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.StreamSources;
import dev.frostlake.metastore.model.NewDataWatch;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamSourceType;
import dev.frostlake.metastore.model.StreamType;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.View;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.SnapshotSequence;

import java.util.List;

/**
 * Follows the one table or view an alert on new data reads (see {@link NewDataWatch}): the condition runs with a
 * {@code CHANGES (INFORMATION => APPEND_ONLY)} clause after that source, from where the alert last read it.
 */
public final class NewDataReads {

    /** The name the clause gives the watching stream. No schema lists it: it stands only for the running evaluation. */
    private static final String ARRIVALS = "new data of the alert";
    /** The stream of the evaluation running on this thread. */
    private static final ThreadLocal<Stream> READING = new ThreadLocal<>();
    /** Where the evaluation's read of the stream ends: the records captured by then, and the number past them. */
    private static final ThreadLocal<long[]> READ_TO = new ThreadLocal<>();

    private NewDataReads() {
    }

    /**
     * Starts watching the source of a condition, from now on, names read in the session's current schema.
     *
     * @param queryExecutor the executor that reads the condition
     * @param alertName     the alert's name
     * @param condition     the condition's text
     * @param replaced      whether the source took the place of the one watched before, all of whose rows are then new
     * @return the watch, or null when the source is not there
     */
    public static NewDataWatch watch(final QueryExecutor queryExecutor, final String alertName,
                                     final String condition, final boolean replaced) {
        final FrostlakeParser.SqlScriptContext script = queryExecutor.queryStatementOf(condition);
        final FrostlakeParser.TableSourceContext source = script == null ? null
            : sourceOf(script.flowChain().get(0).statement().get(0).queryStatement().selectStatement());
        final String[] written = source == null ? null : nameOf(queryExecutor, source);
        if (written == null) {
            return null;
        }
        final Catalog catalog = queryExecutor.getCatalog();
        final String[] parts = QualifiedName.parse(queryExecutor.searchPathQualified(QualifiedName.join(written)))
            .parts();
        final Schema home = catalog.requireOwningSchema(QualifiedName.of(parts));
        final String name = parts[parts.length - 1];
        final String full = home.qualifiedName(name);
        final Stream arrivals;
        View view = null;
        if (home.hasTable(name)) {
            final Table table = home.getTable(name);
            arrivals = new Stream(alertName, full, StreamSourceType.TABLE, StreamType.APPEND_ONLY, false);
            arrivals.bindSourceTable(table);
            if (replaced) {
                new StreamStart(queryExecutor, catalog).forTable(arrivals, table, full, null, true);
            }
        } else if (home.hasView(name)) {
            view = home.getView(name);
            final List<String> bases = queryExecutor.viewNewDataTables(view, home);
            arrivals = new Stream(alertName, full, StreamSourceType.VIEW, StreamType.APPEND_ONLY, false);
            arrivals.setBaseTableNames(bases);
            arrivals.bindBaseTables(StreamSources.viewBases(catalog, home, bases));
            arrivals.restoreOffsetSequence(SnapshotSequence.mark());
        } else {
            return null;
        }
        return new NewDataWatch(arrivals, full, view, source.timeTravelClause() != null ? condition
            : readingArrivals(condition, source));
    }

    /**
     * Whether the watched name reads another table or view than the one watched: it was dropped or replaced.
     *
     * @param catalog the catalog
     * @param watch   the watch
     * @return whether the source is to be watched afresh
     */
    public static boolean replaced(final Catalog catalog, final NewDataWatch watch) {
        final String[] parts = QualifiedName.parse(watch.getSource()).parts();
        final Schema home;
        try {
            home = catalog.requireOwningSchema(QualifiedName.of(parts));
        } catch (final RuntimeException gone) {
            return false;
        }
        final String name = parts[parts.length - 1];
        if (watch.getView() == null) {
            return home.hasTable(name) && !StreamSources.captures(catalog, home, watch.getArrivals(),
                home.getTable(name));
        }
        return home.hasView(name) && (home.getView(name) != watch.getView()
            || StreamSources.baseTablesOf(catalog, watch.getArrivals()) == null);
    }

    /**
     * The stream of the evaluation running on this thread, where a {@code STREAM => '<name>'} point names it.
     *
     * @param name the name the point writes
     * @return the stream, or null when the name is any other stream's
     */
    public static Stream named(final String name) {
        return ARRIVALS.equals(name) ? READING.get() : null;
    }

    /**
     * Begins an evaluation on this thread: until {@link #end} its condition reads the rows of the first commit that
     * the alert has not read yet. An alert is evaluated once for each inserting statement, over the rows of that
     * statement alone (live-verified).
     *
     * @param watch the alert's watch
     */
    public static void begin(final NewDataWatch watch) {
        final Stream arrivals = watch.getArrivals();
        final long cut = arrivals.firstCommitCut();
        READING.set(arrivals);
        READ_TO.set(new long[] {cut, arrivals.offsetPast(cut)});
    }

    /** Ends the evaluation {@link #begin} began: the rows it read, or was to read, are new no more. */
    public static void end() {
        final long[] readTo = READ_TO.get();
        READING.get().consumeTo(readTo[0], readTo[1]);
        READING.remove();
        READ_TO.remove();
    }

    /**
     * Where the evaluation running on this thread reads its stream to.
     *
     * @param stream the stream read
     * @return how many of its records were captured by then and the number past them, or null for any other stream
     */
    public static long[] readTo(final Stream stream) {
        return READING.get() == stream ? READ_TO.get() : null;
    }

    private static String readingArrivals(final String condition, final FrostlakeParser.TableSourceContext source) {
        final int after = condition.offsetByCodePoints(0, source.getStop().getStopIndex() + 1);
        return condition.substring(0, after) + " CHANGES (INFORMATION => APPEND_ONLY) AT (STREAM => '" + ARRIVALS
            + "')" + condition.substring(after);
    }

    /** The table or view reference a condition's query reads, through any parentheses and derived tables; or null. */
    private static FrostlakeParser.TableSourceContext sourceOf(final FrostlakeParser.SelectStatementContext select) {
        final FrostlakeParser.SelectOperandContext operand = select.selectOperand(0);
        if (operand.selectStatement() != null) {
            return sourceOf(operand.selectStatement());
        }
        final FrostlakeParser.TableExpressionContext from = operand.selectClause() == null ? null
            : operand.selectClause().tableExpression();
        return from == null ? null : sourceOf(from.tableReference(0));
    }

    private static FrostlakeParser.TableSourceContext sourceOf(final FrostlakeParser.TableReferenceContext reference) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        if (source.selectStatement() != null) {
            return sourceOf(source.selectStatement());
        }
        return source.tableReference() != null ? sourceOf(source.tableReference()) : source;
    }

    /**
     * The parts of the name a source is written by, one inside IDENTIFIER('…') too, and one a variable of the session
     * that starts the alert holds inside IDENTIFIER($…): the evaluations, sessions of their own, then fail on the
     * variable as an alert on a schedule does. Null for any other source and for a variable the session has not got.
     */
    private static String[] nameOf(final QueryExecutor queryExecutor,
                                   final FrostlakeParser.TableSourceContext source) {
        if (source.tableQualifiedName() != null) {
            return ParseTreeText.qualifiedNameParts(source.tableQualifiedName());
        }
        if (source.KW_IDENTIFIER_REF() != null && source.identifierArgument() != null
                && source.identifierArgument().STRING_LITERAL() != null) {
            return QualifiedName.parse(SqlIdentifiers.canonicalText(
                SqlStringLiterals.decode(source.identifierArgument().STRING_LITERAL().getText()))).parts();
        }
        if (source.KW_IDENTIFIER_REF() != null && source.identifierArgument() != null) {
            try {
                return queryExecutor.resolveIdentifierArgument(source.identifierArgument());
            } catch (final RuntimeException unresolved) {
                return null;
            }
        }
        return null;
    }
}
