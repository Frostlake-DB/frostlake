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

import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableComputing;
import dev.frostlake.metastore.model.DynamicTableDeltaState;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.metastore.model.DynamicTableRefreshChange;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableRowsDiff;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.stream.StreamRowIds;
import dev.frostlake.transaction.Transaction;
import dev.frostlake.transaction.TransactionManager;
import dev.frostlake.types.NumericType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Refreshes a dynamic table by the change of its input: the rows of the input that came, went or were rewritten
 * since the table's last refresh are found, the table's query runs over the rows they concern alone, and what it
 * answers replaces what those rows answered before. Every other row the table holds stays as it is.
 *
 * <p>Which tables refresh so is {@link DynamicTableDeltaRule}'s to say. For a query that answers rows of one
 * relation the rows that concern a change are the rows that came. For a query that keeps the first row of each key
 * they are every row of the keys the change touches, which are found by the identities kept for each key.
 *
 * <p>The table's rows stand in the order its query answers them: by the place of the input row each came from. The
 * rows an input row answered are found by counting (see {@link DynamicTableDeltaState#firstRows()}); the counts are
 * drawn once after a refresh by the whole query, by a query that answers only places, and carried from one refresh
 * by change to the next.
 */
final class DynamicTableDeltaRefresher {

    /** The column a row of the input carries its place in; no name a table may hold. */
    static final String PLACE_COLUMN = "FL$ROW_PLACE";

    /** How many input rows refreshes by change looked at one by one, in this JVM. */
    private static final AtomicLong ROWS_STEPPED = new AtomicLong();

    private final QueryExecutor executor;
    private final Catalog catalog;
    private final StorageEngine storage;
    private final FunctionRegistry functions;
    private final TransactionManager transactions;

    DynamicTableDeltaRefresher(final QueryExecutor executor, final Catalog catalog, final StorageEngine storage,
                               final FunctionRegistry functions, final TransactionManager transactions) {
        this.executor = executor;
        this.catalog = catalog;
        this.storage = storage;
        this.functions = functions;
        this.transactions = transactions;
    }

    /** How many input rows were looked at one by one to place what changed: a count for tests of what that costs. */
    static long rowsStepped() {
        return ROWS_STEPPED.get();
    }

    /**
     * Looks at what a refresh has to do: whether the table follows the change of its input, the input's rows as
     * they stand, and what changed in them since the last refresh. Nothing is computed and nothing changed.
     *
     * @param home         the schema the table lives in
     * @param dynamicTable the dynamic table
     * @param definitions  what its query reads beside its inputs' rows now, or null where it is not repeatable
     * @param session      the session parameters the refresh runs under
     * @return what the refresh found
     */
    DynamicTableRefreshLook look(final Schema home, final DynamicTable dynamicTable, final String definitions,
                                 final String session) {
        return look(home, dynamicTable, definitions, session, false);
    }

    /**
     * {@link #look(Schema, DynamicTable, String, String)} for a refresh that may compute with the engine let go:
     * what changed in a dynamic table the query reads is then found by the computation where the look would have
     * to compare the two lists of rows whole - several refreshes of that table lie between - which costs with the
     * table's size and would be done holding the engine.
     *
     * @param computesLater whether the comparison of two whole lists may be left to the computation
     */
    DynamicTableRefreshLook look(final Schema home, final DynamicTable dynamicTable, final String definitions,
                                 final String session, final boolean computesLater) {
        final DynamicTableRefreshLook look = new DynamicTableRefreshLook();
        look.session = session;
        look.comparesLater = computesLater;
        look.definitions = definitions;
        final List<DeltaRefreshShape> shapes = new ArrayList<>(1);
        final String judged = DynamicTableDeltaRule.judge(catalog, functions, home.getDatabaseName(), home.getName(),
            dynamicTable, definitions, shapes);
        if (shapes.isEmpty()) {
            look.wholeBecause = judged;
            return look;
        }
        look.shape = shapes.get(0);
        look.wholeBecause = take(look, dynamicTable);
        if (look.wholeBecause != null) {
            return look;
        }
        look.state = dynamicTable.getDeltaState();
        final DynamicTableRefresh last = dynamicTable.lastRefresh();
        if (look.state == null) {
            look.wholeBecause = "the input's rows as the last refresh read them are not kept";
        } else if (last == null || last.rowsVersion() != look.state.rowsVersion()
                || !DynamicTableRefreshRecorder.inStep(dynamicTable, last)) {
            look.wholeBecause = "the table's rows are not the rows its last refresh by change left";
        } else if (!definitions.equals(dynamicTable.getRefreshDefinitions())) {
            look.wholeBecause = "a definition the query reads changed";
        } else if (!session.equals(look.state.session())) {
            look.wholeBecause = "the session's parameters are not those of the last refresh";
        } else if (last.hasRowIds() != look.shape.identified) {
            // The whole query would know the rows by the input rows' identities, or would not: the change must too.
            look.wholeBecause = "the table's rows are not known by an identity as the query's answer would be";
        } else {
            look.wholeBecause = changed(look, dynamicTable);
        }
        if (look.wholeBecause == null) {
            // What the computation reads of the table and of its input's shape, as it stands now: each is replaced,
            // never changed, by a later refresh, so the computation may read them holding nothing.
            look.last = last;
            look.image = dynamicTable.getRefreshImage();
            look.imagePartitions = DynamicTableRefreshRecorder.heldPartitions(dynamicTable, look.image.size());
            look.inputColumns = new ArrayList<>(look.shape.table != null ? look.shape.table.getColumns()
                : look.shape.upstream.getResolvedColumns());
        }
        return look;
    }

    /**
     * Whether what a refresh by change computed from still stands, for one that computed with the engine let go
     * and holds it again: the table's rows and what it keeps of its input are the ones looked at, its query is of
     * the shape judged and reads the very table or dynamic table it read, and the session's parameters are the ones
     * computed under. Rows the input took meanwhile change nothing: the refresh is of the input as the look found
     * it, and the next one starts there.
     *
     * @param home         the schema the table lives in
     * @param dynamicTable the dynamic table
     * @param look         what the refresh found, and computed from
     * @param definitions  what the query reads beside its inputs' rows now, or null where it is not repeatable
     * @param session      the session parameters now
     * @return why the computation no longer stands, or null where it does
     */
    String lapse(final Schema home, final DynamicTable dynamicTable, final DynamicTableRefreshLook look,
                 final String definitions, final String session) {
        if (dynamicTable.lastRefresh() != look.last || dynamicTable.getDeltaState() != look.state
                || dynamicTable.getRefreshImage() != look.image) {
            return "the table was refreshed meanwhile";
        }
        if (definitions == null || !definitions.equals(look.definitions)) {
            return "a definition the query reads changed";
        }
        if (!session.equals(look.session)) {
            return "the session's parameters changed";
        }
        final List<DeltaRefreshShape> shapes = new ArrayList<>(1);
        DynamicTableDeltaRule.judge(catalog, functions, home.getDatabaseName(), home.getName(), dynamicTable,
            definitions, shapes);
        if (shapes.isEmpty() || shapes.get(0).table != look.shape.table
                || shapes.get(0).upstream != look.shape.upstream
                || !shapes.get(0).lineageQuery.equals(look.shape.lineageQuery)) {
            return "the query no longer reads what it read";
        }
        if (look.shape.table != null) {
            final String name = look.shape.table.getQualifiedName();
            if (name == null || !storage.hasTable(name) || !look.tableNow.isOf(storage.getTableStorage(name))) {
                return "the table the query reads was replaced";
            }
        }
        return null;
    }

    /** Takes the input's rows as they stand; answers why they cannot be followed, or null. */
    private String take(final DynamicTableRefreshLook look, final DynamicTable dynamicTable) {
        final DeltaRefreshShape shape = look.shape;
        if (shape.upstream != null) {
            look.upstreamNow = shape.upstream.lastRefresh();
            return look.upstreamNow == null ? "the dynamic table the query reads has no refresh" : null;
        }
        final String name = shape.table.getQualifiedName();
        if (name == null || !storage.hasTable(name)) {
            return "the table the query reads stores no rows";
        }
        final Transaction own = transactions == null ? null : transactions.getCurrentTransaction();
        if (own != null && own.concerns(name)) {
            return "the session's open transaction holds changes of the input";
        }
        final TableStorage rows = storage.getTableStorage(name);
        look.tableNow = rows.rowsState();
        look.inputWrites = rows.writeCount();
        return null;
    }

    /** Finds what changed in the input since the last refresh; answers why it cannot be told, or null. */
    private String changed(final DynamicTableRefreshLook look, final DynamicTable dynamicTable) {
        final DynamicTableDeltaState state = look.state;
        final int held;
        if (look.shape.upstream != null) {
            final DynamicTableRefresh read = state.upstreamRead();
            if (read == null || !look.shape.upstream.keepsRowsOf(read)) {
                return "the refresh of its input the last refresh read is no longer kept";
            }
            held = read.size();
            final DynamicTableRefreshChange change = look.upstreamNow.changeSince(read);
            if (change != null) {
                look.removed = change.removed();
                look.added = change.added();
            } else if (look.upstreamNow.rowsVersion() == read.rowsVersion()) {
                look.removed = new int[0];
                look.added = new int[0];
            } else if (look.comparesLater) {
                // The two lists never change: the computation compares them, holding nothing.
                return null;
            } else {
                final int[][] between = DynamicTableRowsDiff.between(read.heldRows(), look.upstreamNow.heldRows());
                look.removed = between[0];
                look.added = between[1];
            }
        } else {
            final TableRowsState read = state.tableRead();
            final TableStorage now = storage.getTableStorage(look.shape.table.getQualifiedName());
            if (read == null || !read.isOf(now)) {
                return "the table the query reads was replaced";
            }
            held = read.size();
            final TableRowsDiff diff = TableRowsDiff.between(read, look.tableNow);
            if (diff == null) {
                return "the input's rows do not stand in the order of their identities";
            }
            look.removed = diff.removed();
            look.added = diff.added();
        }
        if (look.removed.length == held) {
            // Nothing the table holds stays: its query answers the rows that came whole, and faster.
            return held == 0 ? "the input held no row at the last refresh" : "every row of the input was replaced";
        }
        return null;
    }

    /**
     * Computes a refresh by change, reading the table's state and changing none of it.
     *
     * @param home         the schema the table lives in
     * @param dynamicTable the dynamic table
     * @param look         what the refresh found, a refresh by change
     * @return what the refresh will leave, or null where the change cannot be followed after all: the look then
     *         says why, and the refresh reads the query whole
     */
    DynamicTableRefreshComputed compute(final Schema home, final DynamicTable dynamicTable,
                                        final DynamicTableRefreshLook look) {
        try {
            return computed(home, dynamicTable, look);
        } catch (final RuntimeException failed) {
            // The whole query answers, or refuses in its own words.
            look.wholeBecause = "the change could not be computed: " + failed.getMessage();
            return null;
        }
    }

    /**
     * {@link #compute} that fails where the computation fails. It reads what the look took - the input's rows, the
     * table's last refresh and what the table kept for it - and nothing else of the table or of any table's rows,
     * so it may run on a thread that holds nothing of the engine.
     *
     * @param home         the schema the table lives in
     * @param dynamicTable the dynamic table
     * @param look         what the refresh found, a refresh by change
     * @return what the refresh will leave, or null where the look then says why the change cannot be followed
     */
    DynamicTableRefreshComputed computed(final Schema home, final DynamicTable dynamicTable,
                                         final DynamicTableRefreshLook look) {
        final DeltaRefreshShape shape = look.shape;
        final DynamicTableDeltaState state = look.state;
        final DynamicTableRefresh last = look.last;
        final TableRowsState read = state.tableRead();
        final int oldSize = read != null ? read.size() : state.upstreamRead().size();
        if (look.removed == null) {
            // Left by the look (see #look): what changed between two refreshes of the table read.
            final int[][] between = DynamicTableRowsDiff.between(state.upstreamRead().heldRows(),
                look.upstreamNow.heldRows());
            look.removed = between[0];
            look.added = between[1];
            if (look.removed.length == oldSize) {
                look.wholeBecause = oldSize == 0 ? "the input held no row at the last refresh"
                    : "every row of the input was replaced";
                return null;
            }
        }
        int[] first = state.firstRows();
        int[] hashes = state.hashes();
        Map<Object, long[]> keyRows = state.keyRows();
        if (!state.isMapped()) {
            if (read != null && !read.idsRise()) {
                look.wholeBecause = "the input's rows do not stand in the order of their identities";
                return null;
            }
            first = firstRows(home, dynamicTable, look, oldSize, last.size());
            if (first == null) {
                look.wholeBecause = "the table's rows could not be told from the input rows that answered them";
                return null;
            }
            final List<List<Object>> image = look.image;
            hashes = new int[image.size()];
            for (int i = 0; i < hashes.length; i++) {
                hashes[i] = DynamicTableRefreshRecorder.plainHash(image.get(i));
            }
            if (shape.keyColumns != null) {
                keyRows = new HashMap<>();
                for (int i = 0; i < oldSize; i++) {
                    final Object key = keyOf(read.row(i), shape.keyColumns);
                    keyRows.put(key, with(keyRows.get(key), read.id(i)));
                }
            }
            // The input's rows were read where a query told the places or the keys were drawn.
            look.rowsMapped = shape.placesQuery != null || shape.keyColumns != null ? oldSize : 0;
        }
        // The input rows the query is asked about, by their places in the input as it stands.
        final int[] asked;
        Map<Object, long[]> keyChanges = null;
        if (shape.keyColumns != null) {
            final TableRowsState now = look.tableNow;
            keyChanges = new LinkedHashMap<>();
            for (final int place : look.removed) {
                final Object key = keyOf(read.row(place), shape.keyColumns);
                final long[] ids = keyChanges.containsKey(key) ? keyChanges.get(key) : keyRows.get(key);
                keyChanges.put(key, without(ids, read.id(place)));
            }
            for (final int place : look.added) {
                final Object key = keyOf(now.row(place), shape.keyColumns);
                final long[] ids = keyChanges.containsKey(key) ? keyChanges.get(key) : keyRows.get(key);
                keyChanges.put(key, with(ids, now.id(place)));
            }
            int count = 0;
            for (final long[] ids : keyChanges.values()) {
                count += ids.length;
            }
            asked = new int[count];
            int at = 0;
            for (final long[] ids : keyChanges.values()) {
                for (final long id : ids) {
                    asked[at] = now.positionOf(id);
                    if (asked[at++] < 0) {
                        throw new IllegalStateException("A row kept for a key is no row of the input");
                    }
                }
            }
            Arrays.sort(asked);
            look.keys = keyChanges.size();
        } else {
            asked = look.added;
        }
        look.rowsRead = asked.length;
        final List<List<List<Object>>> answers = answers(home, dynamicTable, shape, look, asked);
        // One walk over the input as it stands: each row keeps the rows it answered, or takes new ones.
        final int newSize = look.tableNow != null ? look.tableNow.size() : look.upstreamNow.size();
        final int[] newFirst = new int[newSize + 1];
        int[] removedOut = new int[16];
        int removedCount = 0;
        final List<Integer> addedAt = new ArrayList<>();
        final List<List<Object>> addedValues = new ArrayList<>();
        final List<String> addedIds = last.hasRowIds() ? new ArrayList<String>() : null;
        int out = 0;
        long stepped = 0;
        int old = 0;
        int r = 0;
        int a = 0;
        int e = 0;
        for (int place = 0; place < newSize; place++) {
            newFirst[place] = out;
            final boolean came = a < look.added.length && look.added[a] == place;
            final boolean wasAsked = e < asked.length && asked[e] == place;
            if (!came && !wasAsked && (r >= look.removed.length || look.removed[r] != old)) {
                // The input rows up to the next that came, went or was asked about keep what they answered: where
                // it stands moves for all of them alike.
                int length = Math.min(newSize - place, oldSize - old);
                length = a < look.added.length ? Math.min(length, look.added[a] - place) : length;
                length = e < asked.length ? Math.min(length, asked[e] - place) : length;
                length = r < look.removed.length ? Math.min(length, look.removed[r] - old) : length;
                if (length <= 0) {
                    throw new IllegalStateException("A row of the input neither stayed nor came");
                }
                final int moved = out - first[old];
                for (int i = 0; i < length; i++) {
                    newFirst[place + i] = first[old + i] + moved;
                }
                old += length;
                out = first[old] + moved;
                place += length - 1;
                continue;
            }
            stepped++;
            List<List<Object>> answered = null;
            if (came) {
                a++;
                if (!wasAsked) {
                    throw new IllegalStateException("A row that came was not handed to the query");
                }
                answered = answers.get(e++);
            } else {
                while (r < look.removed.length && look.removed[r] == old) {
                    for (int gone = first[old]; gone < first[old + 1]; gone++) {
                        removedOut = grown(removedOut, removedCount);
                        removedOut[removedCount++] = gone;
                    }
                    old++;
                    r++;
                }
                final int had = first[old + 1] - first[old];
                if (wasAsked) {
                    answered = answers.get(e++);
                    if (had > 0 && !answered.isEmpty()) {
                        // The row answered a row of the table before and does still: that row stays as it is.
                        answered = null;
                    } else {
                        for (int gone = first[old]; gone < first[old + 1]; gone++) {
                            removedOut = grown(removedOut, removedCount);
                            removedOut[removedCount++] = gone;
                        }
                    }
                }
                if (answered == null) {
                    out += had;
                }
                old++;
            }
            if (answered != null) {
                for (final List<Object> values : answered) {
                    addedAt.add(Integer.valueOf(out++));
                    addedValues.add(values);
                    if (addedIds != null) {
                        addedIds.add(StreamRowIds.ofJoinedRows(Collections.singletonList(
                            Long.valueOf(look.tableNow.id(place)))));
                    }
                }
            }
        }
        while (old < oldSize) {
            if (r >= look.removed.length || look.removed[r] != old) {
                throw new IllegalStateException("A row of the input neither stayed nor went");
            }
            for (int gone = first[old]; gone < first[old + 1]; gone++) {
                removedOut = grown(removedOut, removedCount);
                removedOut[removedCount++] = gone;
            }
            old++;
            r++;
        }
        newFirst[newSize] = out;
        ROWS_STEPPED.addAndGet(stepped);
        final int[] places = new int[addedAt.size()];
        for (int i = 0; i < places.length; i++) {
            places[i] = addedAt.get(i).intValue();
        }
        final DynamicTableRefreshComputed computed = DynamicTableDeltaMerge.merge(look.image, last,
            look.imagePartitions, hashes, Arrays.copyOf(removedOut, removedCount), places, addedValues, addedIds);
        computed.firstRows = newFirst;
        computed.keyRows = keyRows;
        computed.keyChanges = keyChanges;
        return computed;
    }

    /**
     * Where the rows each input row answered stand among the table's rows, for the input as the last refresh read
     * it: found by asking the query for the place of the row each of its answers came from. Null where the answers
     * do not come in the input's order or are not as many as the rows the table holds.
     */
    private int[] firstRows(final Schema home, final DynamicTable dynamicTable, final DynamicTableRefreshLook look,
                            final int inputSize, final int held) {
        final DeltaRefreshShape shape = look.shape;
        final DynamicTableDeltaState state = look.state;
        final int[] first = new int[inputSize + 1];
        if (shape.placesQuery == null) {
            if (held != inputSize) {
                return null;
            }
            for (int i = 0; i <= inputSize; i++) {
                first[i] = i;
            }
            return first;
        }
        final List<Row> carried = new ArrayList<>(inputSize);
        for (int i = 0; i < inputSize; i++) {
            carried.add(carried(state.tableRead() != null ? state.tableRead().row(i).getValues()
                : state.upstreamRead().rowAt(i), i));
        }
        final ResultSet places = run(home, dynamicTable, look, shape.placesQuery, carried);
        if (places.getRows().size() != held) {
            return null;
        }
        final int[] counts = new int[inputSize];
        int lastPlace = 0;
        for (final Row row : places.getRows()) {
            final int place = ((Number) row.getValue(row.size() - 1)).intValue();
            if (place < lastPlace) {
                return null;
            }
            lastPlace = place;
            counts[place]++;
        }
        for (int i = 0; i < inputSize; i++) {
            first[i + 1] = first[i] + counts[i];
        }
        return first;
    }

    /** The rows the table's query answers for some rows of the input, by the number of the row each came from. */
    private List<List<List<Object>>> answers(final Schema home, final DynamicTable dynamicTable,
                                             final DeltaRefreshShape shape, final DynamicTableRefreshLook look,
                                             final int[] asked) {
        final List<List<List<Object>>> answers = new ArrayList<>(asked.length);
        for (int i = 0; i < asked.length; i++) {
            answers.add(new ArrayList<List<Object>>(1));
        }
        if (asked.length == 0) {
            return answers;
        }
        final List<Row> carried = new ArrayList<>(asked.length);
        for (int i = 0; i < asked.length; i++) {
            carried.add(carried(look.tableNow != null ? look.tableNow.row(asked[i]).getValues()
                : look.upstreamNow.rowAt(asked[i]), i));
        }
        final ResultSet answered = run(home, dynamicTable, look, shape.lineageQuery, carried);
        final int width = answered.getColumns().size();
        final List<Integer> shown = new ArrayList<>();
        final List<ResultSetColumn> columns = new ArrayList<>();
        for (int c = 0; c < width - 1; c++) {
            // A star the query writes hands on the place too; it is no column of the table's.
            if (!PLACE_COLUMN.equals(answered.getColumns().get(c).getName())) {
                shown.add(Integer.valueOf(c));
                columns.add(answered.getColumns().get(c));
            }
        }
        final List<Row> rows = new ArrayList<>(answered.getRows().size());
        final int[] from = new int[answered.getRows().size()];
        int lastFrom = 0;
        for (final Row row : answered.getRows()) {
            final List<Object> values = new ArrayList<>(shown.size());
            for (final Integer c : shown) {
                values.add(row.getValue(c.intValue()));
            }
            from[rows.size()] = ((Number) row.getValue(width - 1)).intValue();
            if (from[rows.size()] < lastFrom) {
                throw new IllegalStateException("The query does not answer its rows in the input's order");
            }
            lastFrom = from[rows.size()];
            rows.add(new Row(values));
        }
        // A table whose rows are not known by an identity holds them under its own column list.
        final boolean identified = look.last.hasRowIds();
        final ResultSet shaped = new ResultSet(columns, rows);
        final List<Row> held = identified ? rows : DynamicTableColumns.rows(dynamicTable, shaped, shaped).getRows();
        for (int i = 0; i < held.size(); i++) {
            final List<List<Object>> answer = answers.get(from[i]);
            if (shape.keyColumns != null && !answer.isEmpty()) {
                throw new IllegalStateException("A key keeps more than one row");
            }
            answer.add(held.get(i).getValues());
        }
        return answers;
    }

    /** Runs a query of the table's over rows standing for its input, where the table's own query reads its names. */
    private ResultSet run(final Schema home, final DynamicTable dynamicTable, final DynamicTableRefreshLook look,
                          final String query, final List<Row> carried) {
        final DeltaRefreshShape shape = look.shape;
        final List<TableColumn> inputColumns = look.inputColumns;
        final List<ResultSetColumn> columns = new ArrayList<>(inputColumns.size() + 1);
        for (final TableColumn column : inputColumns) {
            columns.add(new ResultSetColumn(column.getName(), column.getDataType(), shape.bare));
        }
        columns.add(new ResultSetColumn(PLACE_COLUMN, NumericType.NUMBER, shape.bare));
        final ResultSet standIn = new ResultSet(columns, carried);
        final Map<String, ResultSet> standIns = new HashMap<>();
        standIns.put(shape.bare, standIn);
        standIns.put(shape.written, standIn);
        final String savedDatabase = catalog.heldDatabaseName();
        final String savedSchema = catalog.heldSchemaName();
        catalog.restoreContext(dynamicTable.getDefinitionDatabase() != null ? dynamicTable.getDefinitionDatabase()
            : home.getDatabaseName(), dynamicTable.getDefinitionDatabase() != null
            ? dynamicTable.getDefinitionSchema() : home.getName());
        try {
            return executor.executeSelectFromContextWithCTEs(executor.parseSelectStatement(query), null, standIns);
        } finally {
            catalog.restoreContext(savedDatabase, savedSchema);
        }
    }

    private static Row carried(final List<Object> values, final int place) {
        final List<Object> carried = new ArrayList<>(values.size() + 1);
        carried.addAll(values);
        carried.add(Long.valueOf(place));
        return new Row(carried);
    }

    /** A row's key: the values of the key's columns as a window partitions by them. */
    static Object keyOf(final Row row, final int[] keyColumns) {
        if (keyColumns.length == 1) {
            return ValueComparisons.canonicalGroupKeyValue(row.getValue(keyColumns[0]));
        }
        final Object[] key = new Object[keyColumns.length];
        for (int i = 0; i < key.length; i++) {
            key[i] = ValueComparisons.canonicalGroupKeyValue(row.getValue(keyColumns[i]));
        }
        return Arrays.asList(key);
    }

    /** The identities with one more, kept rising. */
    private static long[] with(final long[] ids, final long id) {
        if (ids == null || ids.length == 0) {
            return new long[] {id};
        }
        final long[] grown = Arrays.copyOf(ids, ids.length + 1);
        int at = ids.length;
        while (at > 0 && grown[at - 1] > id) {
            grown[at] = grown[at - 1];
            at--;
        }
        grown[at] = id;
        return grown;
    }

    /** The identities without one of them. */
    private static long[] without(final long[] ids, final long id) {
        final int at = ids == null ? -1 : Arrays.binarySearch(ids, id);
        if (at < 0) {
            throw new IllegalStateException("A row that went was not kept for its key");
        }
        final long[] fewer = new long[ids.length - 1];
        System.arraycopy(ids, 0, fewer, 0, at);
        System.arraycopy(ids, at + 1, fewer, at, fewer.length - at);
        return fewer;
    }

    private static int[] grown(final int[] held, final int used) {
        return used < held.length ? held : Arrays.copyOf(held, held.length * 2);
    }

    /**
     * Keeps, once a refresh is published, what the next one follows its input's change by: the input as this refresh
     * read it and, after a refresh by change, where the rows each input row answered stand.
     *
     * @param dynamicTable the dynamic table, its refresh published
     * @param look         what the refresh found
     * @param computed     what a refresh by change computed, or null after a refresh by the whole query
     */
    void published(final DynamicTable dynamicTable, final DynamicTableRefreshLook look,
                   final DynamicTableRefreshComputed computed) {
        final DynamicTableRefresh left = dynamicTable.lastRefresh();
        if (look.shape == null || left == null || look.tableNow == null && look.upstreamNow == null) {
            dynamicTable.setDeltaState(null);
            return;
        }
        if (computed == null || computed.firstRows == null) {
            dynamicTable.setDeltaState(new DynamicTableDeltaState(look.tableNow, look.upstreamNow,
                left.rowsVersion(), look.session, null, null, null));
            return;
        }
        // The refresh read the table's query, over the rows the change concerns.
        dynamicTable.noteQueryRead();
        Map<Object, long[]> keyRows = computed.keyRows;
        if (computed.keyChanges != null) {
            final DynamicTableComputing inFlight = dynamicTable.computing();
            if (inFlight != null && !inFlight.isOwn()) {
                // Another refresh of the table computes with the engine let go and reads the keys as its look
                // found them: they are left as they are for it, and this refresh keeps a list of its own.
                keyRows = new HashMap<>(keyRows);
            }
            for (final Map.Entry<Object, long[]> key : computed.keyChanges.entrySet()) {
                if (key.getValue().length == 0) {
                    keyRows.remove(key.getKey());
                } else {
                    keyRows.put(key.getKey(), key.getValue());
                }
            }
        }
        dynamicTable.setDeltaState(new DynamicTableDeltaState(look.tableNow, look.upstreamNow, left.rowsVersion(),
            look.session, computed.firstRows, computed.hashes, keyRows));
    }

    /**
     * Keeps what the next refresh follows the input's change by after a refresh that was not looked at here: the
     * first one, which a CREATE runs.
     *
     * @param home         the schema the table lives in
     * @param dynamicTable the dynamic table, its refresh published
     * @param session      the session parameters the refresh ran under
     */
    void created(final Schema home, final DynamicTable dynamicTable, final String session) {
        final DynamicTableRefreshLook look = new DynamicTableRefreshLook();
        look.session = session;
        final List<DeltaRefreshShape> shapes = new ArrayList<>(1);
        DynamicTableDeltaRule.judge(catalog, functions, home.getDatabaseName(), home.getName(), dynamicTable,
            dynamicTable.getRefreshDefinitions(), shapes);
        if (!shapes.isEmpty()) {
            look.shape = shapes.get(0);
            if (take(look, dynamicTable) != null) {
                look.shape = null;
            }
        }
        published(dynamicTable, look, null);
    }
}
