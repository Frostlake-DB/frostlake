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

import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.StatementResults;
import dev.frostlake.types.VariantType;

import java.util.ArrayList;
import java.util.List;

/**
 * The rows a streaming client sent, as the statement that loads them reads them: the relation {@code
 * TABLE(DATA_SOURCE(TYPE => 'STREAMING'))} stands for while the streaming endpoint runs a pipe's load on the
 * calling thread. The rows reach the engine as values, one VARIANT a row, and never as text of the statement, which
 * is the same short statement for every batch of a pipe.
 *
 * <p>No statement a client sends has such rows: only the endpoint hands a batch over, for the one statement it runs
 * with it, so the source stays what it is everywhere else - a table function nobody can call.
 *
 * <p>A statement the write-ahead log keeps has its batch kept with its record, as the results a statement read by
 * RESULT_SCAN are (see {@link StatementResults}), and its replay reads the batch from there: the statement's text
 * holds none of the rows.
 */
public final class StreamedBatch {

    /** What a row's value is called: the name a positional reference to the first column of a source resolves by. */
    public static final String COLUMN = "COLUMN1";

    /** What the batch is recorded under among the results its statement read: no query ID has this text. */
    private static final String RECORDED_AS = "TABLE(DATA_SOURCE(TYPE => 'STREAMING'))";

    private static final ThreadLocal<ResultSet> HANDED = new ThreadLocal<ResultSet>();
    /** The rows of the batch handed over that its load refused, where the load judged each of them; else none. */
    private static final ThreadLocal<RowsAtFault> AT_FAULT = new ThreadLocal<RowsAtFault>();

    private StreamedBatch() {
    }

    /**
     * A batch as a relation: one VARIANT column, a row for each value.
     *
     * @param values the rows' values, each the VARIANT a row's JSON object reads as
     * @return the relation
     */
    public static ResultSet of(final List<Object> values) {
        final List<ResultSetColumn> columns = new ArrayList<ResultSetColumn>();
        columns.add(new ResultSetColumn(COLUMN, VariantType.VARIANT));
        final List<Row> rows = new ArrayList<Row>(values.size());
        for (final Object value : values) {
            final List<Object> cells = new ArrayList<Object>(1);
            cells.add(value);
            rows.add(new Row(cells));
        }
        return new ResultSet(columns, rows);
    }

    /**
     * Hands the calling thread's next statement its batch. Paired with {@link #release()} in a finally block: the
     * threads that serve requests outlive them.
     *
     * @param batch the batch, as {@link #of} makes one
     */
    public static void handOver(final ResultSet batch) {
        HANDED.set(batch);
        AT_FAULT.remove();
    }

    /** The batch handed to the calling thread's statement, or null: a load replayed from the log has none. */
    public static ResultSet handed() {
        return HANDED.get();
    }

    /**
     * Tells who handed the batch over which of its rows the load refused.
     *
     * @param rows the rows, or null where the load did not judge every row
     */
    public static void refused(final RowsAtFault rows) {
        AT_FAULT.set(rows);
    }

    /**
     * The rows the last load of the calling thread's batch refused, asked for once the load has failed and before the
     * next batch is handed over.
     *
     * @return the rows, or null where the load did not judge every row
     */
    public static RowsAtFault takeRefused() {
        final RowsAtFault rows = AT_FAULT.get();
        AT_FAULT.remove();
        return rows;
    }

    /** Takes the calling thread's batch back, once its statement is over. */
    public static void release() {
        HANDED.remove();
    }

    /**
     * The batch a call of a table function no registry knows reads, where the call is the streaming source and the
     * calling thread's statement has a batch: the one its replay first read, else the one handed over, which a
     * statement the write-ahead log may keep notes as read.
     *
     * @param function  the function's name as written
     * @param arguments the call's named arguments, or null where it has none
     * @return the batch, or null where the call is not the streaming source or the statement has no batch
     */
    public static ResultSet read(final String function, final FrostlakeParser.NamedArgumentListContext arguments) {
        if (!StreamingDataSource.FUNCTION.equalsIgnoreCase(function) || arguments == null
                || !StreamingDataSource.isStreamingType(arguments.namedArgument())) {
            return null;
        }
        final ResultSet replayed = HANDED.get() == null ? StatementResults.replayed(RECORDED_AS) : null;
        if (replayed != null) {
            return replayed;
        }
        final ResultSet handed = HANDED.get();
        if (handed != null) {
            StatementResults.record(RECORDED_AS, handed);
        }
        return handed;
    }
}
