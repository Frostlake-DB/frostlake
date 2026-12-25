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

import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableDeltaState;
import dev.frostlake.metastore.model.DynamicTableLoggedTexts;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.metastore.model.DynamicTableRefreshRecord;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableRowsState;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Logs the refreshes of dynamic tables on an engine that keeps a write-ahead log: each as what it published, so that
 * it costs the log what it changed, and a restart puts it back without running the table's query.
 *
 * <p>A refresh is logged in three steps that go with its own. At its <em>look</em> it notes the place in the log at
 * which its inputs stand as it reads them ({@link #look}); a replay, whose tables pass through the same states, finds
 * them there again, and the refresh after the restart follows their change from there. Once it has <em>computed</em>,
 * what it changed is written out ({@link #keep}) - holding nothing where the refresh computes so - to a file beside
 * the log where it is much. As it is <em>published</em>, under the engine held alone, the record goes to the log
 * ({@link #append}): the refresh is durable from then on, and a crash before it leaves the table as the refresh before
 * left it.
 */
final class DynamicTableRefreshLog {

    /** How many rows of a stored table are hashed to tell it again. */
    private static final int SAMPLED = 32;

    private final StorageEngine storage;
    private volatile DynamicTableLogSink sink;
    /** Set while the calling thread's refreshes are logged as what they publish. */
    private final ThreadLocal<Boolean> logging = new ThreadLocal<Boolean>();
    /** What the calling thread's refresh changed, written out and not yet logged. */
    private final ThreadLocal<RefreshRowsOutput> kept = new ThreadLocal<RefreshRowsOutput>();

    DynamicTableRefreshLog(final StorageEngine storage) {
        this.storage = storage;
    }

    /** Sets where the refreshes go, or null for an engine that keeps no log. */
    void setSink(final DynamicTableLogSink sink) {
        this.sink = sink;
    }

    /** The calling thread's statement begins to refresh a dynamic table and those it reads. */
    void begin() {
        final DynamicTableLogSink to = sink;
        if (to != null && to.logsRefreshes()) {
            logging.set(Boolean.TRUE);
        }
    }

    /** The statement's refreshes are over: what one of them wrote out and did not publish goes. */
    void end() {
        logging.remove();
        drop();
    }

    /** Whether the calling thread's refreshes are logged as what they publish. */
    boolean isLogging() {
        return Boolean.TRUE.equals(logging.get());
    }

    /** Fails where the engine has shut down, before a refresh is put in place that no log would take. */
    void requireOpen() {
        sink.requireOpen();
    }

    private void drop() {
        final RefreshRowsOutput left = kept.get();
        if (left != null) {
            kept.remove();
            left.discard();
        }
    }

    /**
     * Notes where a refresh reads its inputs. The caller holds the engine alone.
     *
     * @param tables the stored tables the query names, those its views read by the view's name
     * @param behind the dynamic tables it reads, each with its schema
     */
    LoggedRefreshLook look(final List<Table> tables, final Map<String, List<Table>> views,
                           final Map<DynamicTable, Schema> behind, final DynamicTable dynamicTable) {
        final List<LoggedRefreshInput> inputs = new ArrayList<LoggedRefreshInput>();
        boolean named = true;
        for (final Table table : tables) {
            if (table.getQualifiedName() == null) {
                // A table no statement has read yet: a replay is not told of it, and the next refresh reads whole.
                named = false;
                continue;
            }
            final LoggedRefreshInput input = new LoggedRefreshInput("TABLE", table.getQualifiedName());
            tell(input, table);
            inputs.add(input);
        }
        for (final Map.Entry<String, List<Table>> view : views.entrySet()) {
            final LoggedRefreshInput input = new LoggedRefreshInput("VIEW", view.getKey());
            for (final Table table : view.getValue()) {
                named &= tell(input, table);
            }
            inputs.add(input);
        }
        for (final Map.Entry<DynamicTable, Schema> read : behind.entrySet()) {
            if (read.getKey() != dynamicTable) {
                final Schema home = read.getValue();
                final LoggedRefreshInput input = new LoggedRefreshInput("DYNAMIC_TABLE", home.getDatabaseName() + "."
                    + home.getName() + "." + read.getKey().getName());
                input.database = home.getDatabaseName();
                input.schema = home.getName();
                input.table = read.getKey().getName();
                inputs.add(input);
            }
        }
        final DynamicTableLogSink to = sink;
        return new LoggedRefreshLook(inputs, to.position(), to.checkpoint(), named && to.holdsAll(),
            storage.nextRowIdentity());
    }

    /** Tells an input's stored table; false for one no statement has read yet, which has no name to tell it by. */
    private boolean tell(final LoggedRefreshInput input, final Table table) {
        final String name = table.getQualifiedName();
        if (name == null || !storage.hasTable(name)) {
            return name != null;
        }
        final TableRowsState state = storage.getTableStorage(name).rowsState();
        input.tables.add(name);
        input.rows.add(Long.valueOf(state.size()));
        input.samples.add(Integer.valueOf(sample(state)));
        return true;
    }

    /** A hash of a few of a table's rows, spread over it, and of their identities. */
    static int sample(final TableRowsState state) {
        final int size = state.size();
        final int sampled = Math.min(size, SAMPLED);
        int hash = 1;
        for (int i = 0; i < sampled; i++) {
            // The first row, the last, and some between them.
            final int at = sampled == 1 ? 0 : (int) ((long) i * (size - 1) / (sampled - 1));
            hash = 31 * hash + DynamicTableRefreshRecorder.plainHash(state.row(at).getValues());
            hash = 31 * hash + Long.hashCode(state.id(at));
        }
        return hash;
    }

    /**
     * Writes out what a refresh computed, before it is published. A refresh whose change cannot be written fails here,
     * the table as it was.
     *
     * @param computed what the refresh computed
     */
    void keep(final DynamicTableRefreshComputed computed) {
        drop();
        final RefreshRowsOutput out = new RefreshRowsOutput(sink.files());
        try {
            DynamicTableChangeRecord.write(computed, out);
            out.finish();
        } catch (final IOException | RuntimeException unwritten) {
            out.discard();
            throw new RuntimeException("WAL append failed: " + unwritten.getMessage(), unwritten);
        }
        kept.set(out);
    }

    /**
     * Logs a refresh that has just been published, holding the engine as it was published.
     *
     * @param home         the schema the table lives in
     * @param dynamicTable the table, as the refresh left it
     * @param look         what the refresh found and where
     * @param changed      whether the refresh put rows in place, written out by {@link #keep}
     * @param record       its row of the history
     */
    void append(final Schema home, final DynamicTable dynamicTable, final LoggedRefreshLook look,
                final boolean changed, final DynamicTableRefreshRecord record) {
        final DynamicTableLogSink to = sink;
        final LoggedRefresh refresh = of(home, dynamicTable, record,
            changed ? LoggedRefresh.CHANGED : LoggedRefresh.UNCHANGED);
        final DynamicTableRefresh left = dynamicTable.lastRefresh();
        refresh.dataTime = dynamicTable.getLastRefreshedTime();
        refresh.millis = left.getMillis();
        refresh.inputs.addAll(look.inputs);
        refresh.nextRowIdentity = look.nextRowIdentity;
        refresh.nextRowIdentityPublished = storage.nextRowIdentity();
        refresh.certain = look.held && to.holdsAll() && look.checkpoint == to.checkpoint();
        final DynamicTableLoggedTexts told = dynamicTable.getLoggedTexts();
        final boolean stands = told != null && told.checkpoint() == to.checkpoint();
        final String definitions = dynamicTable.getRefreshDefinitions();
        refresh.definitions = definitions;
        refresh.sameDefinitions = stands && definitions != null && definitions.equals(told.definitions());
        final DynamicTableDeltaState state = dynamicTable.getDeltaState();
        String session = null;
        if (state != null && state.rowsVersion() == left.rowsVersion()) {
            refresh.follows = followed(state, dynamicTable, look.inputs);
            session = refresh.follows == null ? null : state.session();
        }
        refresh.session = session;
        refresh.sameSession = stands && session != null && session.equals(told.session());
        final RefreshRowsOutput rows = changed ? kept.get() : null;
        Path file = null;
        if (rows != null) {
            refresh.change = rows.inRecord();
            file = rows.file();
        }
        write(to, refresh, file, look.position);
        // The file is the log's from here.
        kept.remove();
        dynamicTable.setLoggedTexts(new DynamicTableLoggedTexts(to.checkpoint(), definitions, session));
    }

    /**
     * Logs a refresh that failed: its row of the history, and whether the next one is to reinitialize the table.
     */
    void appendFailed(final Schema home, final DynamicTable dynamicTable, final DynamicTableRefreshRecord record) {
        if (isLogging()) {
            final DynamicTableLogSink to = sink;
            write(to, of(home, dynamicTable, record, LoggedRefresh.FAILED), null, to.position());
        }
    }

    private static LoggedRefresh of(final Schema home, final DynamicTable dynamicTable,
                                    final DynamicTableRefreshRecord record, final byte kind) {
        final LoggedRefresh refresh = new LoggedRefresh();
        refresh.kind = kind;
        refresh.database = home.getDatabaseName();
        refresh.schema = home.getName();
        refresh.table = dynamicTable.getName();
        refresh.history = record;
        refresh.reinitRequested = dynamicTable.isReinitRequested();
        return refresh;
    }

    private static void write(final DynamicTableLogSink to, final LoggedRefresh refresh, final Path rows,
                              final long lookedAt) {
        final byte[] bytes;
        try {
            bytes = refresh.toBytes();
        } catch (final IOException unwritten) {
            throw new RuntimeException("WAL append failed: " + unwritten.getMessage(), unwritten);
        }
        to.append(bytes, rows, lookedAt);
    }

    /** The name of the one relation the table keeps the rows of to follow their change, or null for none told. */
    private String followed(final DynamicTableDeltaState state, final DynamicTable dynamicTable,
                            final List<LoggedRefreshInput> inputs) {
        if (state.tableRead() != null) {
            for (final LoggedRefreshInput input : inputs) {
                if (input.table == null && input.tables.size() == 1 && storage.hasTable(input.name)
                        && state.tableRead().isOf(storage.getTableStorage(input.name))) {
                    return input.name;
                }
            }
            return null;
        }
        final Map<DynamicTable, Schema> behind = dynamicTable.getUpstreamRead();
        if (behind != null && state.upstreamRead() != null) {
            for (final Map.Entry<DynamicTable, Schema> read : behind.entrySet()) {
                if (read.getKey().keepsRowsOf(state.upstreamRead())) {
                    return read.getValue().getDatabaseName() + "." + read.getValue().getName() + "."
                        + read.getKey().getName();
                }
            }
        }
        return null;
    }
}
