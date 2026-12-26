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

package dev.frostlake.storage;

import dev.frostlake.values.AggregationFloor;
import dev.frostlake.values.PolicedTrait;
import dev.frostlake.values.RelationStatistics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

public class ResultSet {

    private final List<ResultSetColumn> columns;
    private final List<Row> rows;
    private int currentRow;
    // The affected-row count when this result is a DML statement's count grid, else null. The grid alone
    // cannot say so: a query may name its columns the same way ("number of rows inserted"), and a
    // RESULT_SCAN over a DML result is a query — only the statement that built the grid knows.
    private Long updateCount;
    // What a JDBC client's getUpdateCount() reports for the statement this result answers, or null when
    // the statement answers rows to read. Set by the statement that ran; see JdbcUpdateCounts.
    private Long jdbcUpdateCount;
    // The statistics this result still carries of the catalog table beneath it, when it is a projection
    // of one filtered at most by a WHERE; null otherwise. See RelationStatistics.
    private RelationStatistics relationStatistics;
    private List<AggregationFloor> carriedFloors = Collections.emptyList();
    private Set<PolicedTrait> policedTraits = Collections.emptySet();
    /** Whether these are one step's rows of a recursive CTE, which its term reads with no interval known. */
    private boolean recursiveStep;
    /** Whether a select with no FROM answers this (see {@link #markFromless}). */
    private List<String> fromlessItems;
    /** Whether this is the answer a Snowflake Scripting RETURN handed its CALL or block. */
    private boolean scriptingAnswer;
    /** How many rows a planned result's row stands for, or -1 (see {@link #markCountedRows}). */
    private long countedRows = -1L;
    /** The rows a CTAS wrote or a TRUNCATE removed, when this is that statement's status; null otherwise. */
    private Long rowsInserted;
    private Long rowsDeleted;
    /** The query ID of the statement of a request this result answers, or null (see {@link #markQueryId}). */
    private String queryId;

    public ResultSet(final List<ResultSetColumn> columns, final List<Row> rows) {
        this.columns = new ArrayList<>(columns);
        // A list of its own; a scan's rows go on knowing the chunks they stand in, for who filters the result next.
        this.rows = rows instanceof ScannedRows ? ((ScannedRows) rows).another() : new ArrayList<>(rows);
        this.currentRow = -1;
    }

    public ResultSet(final List<ResultSetColumn> columns) {
        this(columns, new ArrayList<>());
    }

    private ResultSet(final List<ResultSetColumn> columns, final List<Row> rows, final ChunkDescribed scan) {
        this.columns = new ArrayList<>(columns);
        this.rows = scan == rows ? rows : new ArrayList<>(rows);
        this.currentRow = -1;
    }

    /**
     * A result over a scan's rows, which stay the list they are: what reads the result's rows next still learns
     * from them which stored chunks they stand in (see {@link ChunkDescribed}). The list is the result's from here on.
     *
     * @param columns the result's columns
     * @param rows    the scanned rows
     * @param <L>     a list of rows that knows its chunks
     * @return the result
     */
    public static <L extends List<Row> & ChunkDescribed> ResultSet ofScan(final List<ResultSetColumn> columns,
                                                                         final L rows) {
        return new ResultSet(columns, rows, rows);
    }

    /**
     * This result with rows of its own: each row a copy, so a caller that changes one changes nothing the engine
     * holds — the table a row was read from, its time-travel versions, or the result RESULT_SCAN reads back.
     *
     * @return the copy, its counts and statistics as this result's
     */
    public ResultSet detachedCopy() {
        final List<Row> copied = new ArrayList<>(rows.size());
        for (final Row row : rows) {
            copied.add(row.copy());
        }
        final ResultSet copy = new ResultSet(columns, copied);
        copy.updateCount = updateCount;
        copy.jdbcUpdateCount = jdbcUpdateCount;
        copy.relationStatistics = relationStatistics;
        copy.scriptingAnswer = scriptingAnswer;
        copy.rowsInserted = rowsInserted;
        copy.rowsDeleted = rowsDeleted;
        copy.queryId = queryId;
        return copy;
    }

    public List<ResultSetColumn> getColumns() {
        return columns;
    }

    public List<Row> getRows() {
        return rows;
    }

    public void addRow(final Row row) {
        rows.add(row);
    }

    public boolean next() {
        currentRow++;
        return currentRow < rows.size();
    }

    public Object getValue(final int columnIndex) {
        if (currentRow < 0 || currentRow >= rows.size()) {
            throw new RuntimeException("No current row");
        }
        return rows.get(currentRow).getValue(columnIndex);
    }

    public Object getValue(final String columnName) {
        final int index = getColumnIndex(columnName);
        return getValue(index);
    }

    public int getColumnIndex(final String columnName) {
        // The column spelled exactly so first — two result columns may differ only in case — and only
        // then the first whose name matches ignoring case.
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).getName().equals(columnName)) {
                return i;
            }
        }
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).getName().equalsIgnoreCase(columnName)) {
                return i;
            }
        }
        throw new RuntimeException("Column not found: " + columnName);
    }

    public int getRowCount() {
        return rows.size();
    }

    public int getColumnCount() {
        return columns.size();
    }

    public void reset() {
        currentRow = -1;
    }

    /** The affected-row count when this result is a DML statement's count grid, else null. */
    public Long getUpdateCount() {
        return updateCount;
    }

    /**
     * Mark this result as a DML statement's count grid reporting {@code count} affected rows.
     *
     * @param count the affected-row total
     * @return this result
     */
    public ResultSet markUpdateCount(final long count) {
        this.updateCount = Long.valueOf(count);
        return this;
    }

    /**
     * What a JDBC client reports as the update count of the statement this result answers — the count
     * Snowflake's driver hands back from {@code getUpdateCount()} after {@code execute()} answers false —
     * or null when the statement answers rows, which the driver hands back as a result set instead.
     *
     * @return the statement's update count, or null
     */
    public Long getJdbcUpdateCount() {
        return jdbcUpdateCount;
    }

    /**
     * Record the update count a JDBC client reports for the statement this result answers.
     *
     * @param count the statement's update count — the affected rows of DML, 0 for every other statement
     *              that answers no rows — or null when the statement answers rows
     * @return this result
     */
    public ResultSet markJdbcUpdateCount(final Long count) {
        this.jdbcUpdateCount = count;
        return this;
    }

    /**
     * The query ID of the statement of a request this result answers, as RESULT_SCAN reads it back, or null when the
     * statement took none.
     *
     * @return the query ID, or null
     */
    public String getQueryId() {
        return queryId;
    }

    /**
     * Record the query ID the statement this result answers took.
     *
     * @param id the query ID
     * @return this result
     */
    public ResultSet markQueryId(final String id) {
        this.queryId = id;
        return this;
    }

    /** The statistics this result carries of the catalog table beneath it, or null. */
    public RelationStatistics getRelationStatistics() {
        return relationStatistics;
    }

    public void setRelationStatistics(final RelationStatistics relationStatistics) {
        this.relationStatistics = relationStatistics;
    }

    /**
     * The aggregation policies a query reading this result's rows is under, though none is attached to it: those of the
     * relations its rows were read from without being aggregated.
     *
     * @return the floors; empty where there is none
     */
    public List<AggregationFloor> getCarriedFloors() {
        return carriedFloors;
    }

    /** Sets what {@link #getCarriedFloors} answers. */
    public void setCarriedFloors(final List<AggregationFloor> floors) {
        this.carriedFloors = floors;
    }

    /** How the select that answered this result read a relation under an aggregation policy; empty where it read none. */
    public Set<PolicedTrait> getPolicedTraits() {
        return policedTraits;
    }

    /** Sets what {@link #getPolicedTraits} answers. */
    public void setPolicedTraits(final Set<PolicedTrait> traits) {
        this.policedTraits = traits;
    }

    /** Whether a select with no FROM answers this (see {@link #markFromless}). */
    public boolean isFromless() {
        return fromlessItems != null;
    }

    /** The items of the select with no FROM answering this, as written; empty where they are not told, null for any other. */
    public List<String> getFromlessItems() {
        return fromlessItems;
    }

    /**
     * Mark this as the answer of a select with no FROM, whose constants a query reading it folds as its own.
     *
     * @param items the select's items as written, or an empty list where a query reading them is not told them
     * @return this result
     */
    public ResultSet markFromless(final List<String> items) {
        this.fromlessItems = items;
        return this;
    }

    /** Whether these are one step's rows of a recursive CTE (see {@link #markRecursiveStep}). */
    public boolean isRecursiveStep() {
        return recursiveStep;
    }

    /**
     * Mark these as one step's rows of a recursive CTE: its term reads them as a relation the plan knows no interval
     * of.
     *
     * @return this result
     */
    public ResultSet markRecursiveStep() {
        this.recursiveStep = true;
        return this;
    }

    /** Whether this is a Snowflake Scripting RETURN's answer (see {@link #markScriptingAnswer}). */
    public boolean isScriptingAnswer() {
        return scriptingAnswer;
    }

    /**
     * Mark this as the answer a Snowflake Scripting RETURN handed its CALL or block: read by a client, a
     * semi-structured value in it is laid out across lines whatever the session's JSON_INDENT (see
     * VariantJsonFormat#scriptingAnswerText).
     *
     * @return this result
     */
    public ResultSet markScriptingAnswer() {
        this.scriptingAnswer = true;
        return this;
    }

    /**
     * Record the rows the statement this status answers wrote and removed where it is no DML statement — a CREATE
     * TABLE … AS SELECT, a TRUNCATE — which a driver reads beside the status as the statement's stats.
     *
     * @param inserted the rows written
     * @param deleted  the rows removed
     * @return this result
     */
    public ResultSet markRowsChanged(final long inserted, final long deleted) {
        this.rowsInserted = Long.valueOf(inserted);
        this.rowsDeleted = Long.valueOf(deleted);
        return this;
    }

    /**
     * Mark a planned result whose one row stands for {@code rows} rows of a GENERATOR a select counts through it
     * (the executor's GeneratorRowReads).
     *
     * @param rows how many rows the result's row stands for
     * @return this result
     */
    public ResultSet markCountedRows(final long rows) {
        this.countedRows = rows;
        return this;
    }

    /** How many rows a planned result's row stands for (see {@link #markCountedRows}), or -1. */
    public long getCountedRows() {
        return countedRows;
    }

    /** The rows the statement wrote (see {@link #markRowsChanged}), or null when it recorded none. */
    public Long getRowsInserted() {
        return rowsInserted;
    }

    /** The rows the statement removed (see {@link #markRowsChanged}), or null when it recorded none. */
    public Long getRowsDeleted() {
        return rowsDeleted;
    }
}
