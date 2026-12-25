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

import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QueryHistoryTracker;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableDeltaState;
import dev.frostlake.metastore.model.DynamicTableLoggedTexts;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.StreamSourceType;
import dev.frostlake.persistence.RefreshRowsFiles;
import dev.frostlake.storage.SnapshotSequence;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.stream.StreamManager;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Puts the refreshes a write-ahead log holds back in place as the log is replayed, without running a table's query:
 * the rows, the refresh's place in the history and in time travel, the changes of the streams on the table, and what
 * the table's next refresh compares and follows.
 *
 * <p>What the next refresh follows are the inputs as this one read them, which the log does not hold: the replay
 * passes through the state they were in, and {@link #look} takes them there. They are taken for what the refresh read
 * only where the replay stored as many rows as the engine had when it first ran - so each row has the identity it had
 * - and each table holds as many rows as it did and the same ones where a few are compared. Where they are not, the
 * table holds the refresh's rows all the same, and its next refresh reads its query whole. The rows a refresh knew by
 * the identities of the rows they came from are known by them again where the replay has stored as many rows by the
 * refresh's publication as the engine had, and by none otherwise.
 */
public final class DynamicTableRefreshReplay {

    private static final Logger logger = LoggerFactory.getLogger(DynamicTableRefreshReplay.class);

    private final Catalog catalog;
    private final StorageEngine storage;
    private final StreamManager streams;
    private final QueryHistoryTracker history;
    private final EngineConfig config;
    /** The checkpoint the replayed records follow. */
    private long checkpoint;

    DynamicTableRefreshReplay(final Catalog catalog, final StorageEngine storage, final StreamManager streams,
                              final QueryHistoryTracker history, final EngineConfig config) {
        this.catalog = catalog;
        this.storage = storage;
        this.streams = streams;
        this.history = history;
        this.config = config;
    }

    /**
     * Reads a logged refresh.
     *
     * @param bytes the refresh as the log keeps it
     * @return the refresh, for {@link #look} and {@link #apply}
     * @throws IOException when the bytes are no refresh this engine knows
     */
    public ReplayedRefresh read(final byte[] bytes) throws IOException {
        return new ReplayedRefresh(LoggedRefresh.of(bytes));
    }

    /**
     * Takes a refresh's inputs as they stand: the replay is at the place in the log at which the refresh read them.
     *
     * @param replayed the refresh
     * @param inPlace  false where that place is no longer in the log, a checkpoint having been written between the
     *                 refresh's look and its publication: the inputs stand later than the refresh read them
     */
    public void look(final ReplayedRefresh replayed, final boolean inPlace) {
        final LoggedRefresh refresh = replayed.refresh;
        if (refresh.kind == LoggedRefresh.FAILED) {
            return;
        }
        boolean same = inPlace && refresh.certain && storage.nextRowIdentity() == refresh.nextRowIdentity;
        for (final LoggedRefreshInput input : refresh.inputs) {
            if (input.table != null) {
                same &= lookAtDynamicTable(replayed, input);
                continue;
            }
            final Map<Long, Long> partitions = new LinkedHashMap<Long, Long>();
            for (int i = 0; i < input.tables.size(); i++) {
                final String name = input.tables.get(i);
                if (!storage.hasTable(name)) {
                    same = false;
                    continue;
                }
                final TableStorage read = storage.getTableStorage(name);
                final TableRowsState state = read.rowsState();
                same &= state.size() == input.rows.get(i).longValue()
                    && DynamicTableRefreshLog.sample(state) == input.samples.get(i).intValue();
                if (state.size() > 0) {
                    partitions.put(Long.valueOf(read.writeMark()), Long.valueOf(state.size()));
                }
                replayed.created.put(name, read.metadata().getCreatedTime());
                if (input.name.equals(refresh.follows)) {
                    replayed.tableRead = state;
                }
            }
            replayed.partitions.put(input.name, partitions);
        }
        replayed.same = same;
        if (!same) {
            logger.debug("The inputs of a logged refresh of {} are not what it read", replayed.describe());
        }
    }

    private boolean lookAtDynamicTable(final ReplayedRefresh replayed, final LoggedRefreshInput input) {
        final Schema home = schema(input.database, input.schema);
        final DynamicTable read = home != null && home.hasDynamicTable(input.table)
            ? home.getDynamicTable(input.table) : null;
        if (read == null) {
            return false;
        }
        replayed.behind.put(read, home);
        replayed.partitions.put(input.name, read.partitions());
        if (input.name.equals(replayed.refresh.follows)) {
            replayed.upstreamRead = read.lastRefresh();
        }
        return true;
    }

    /**
     * Puts a refresh back in place, at its own place in the log.
     *
     * @param replayed the refresh, its inputs looked at
     * @param files    the files beside the log
     * @param rowsRef  the one that holds the refresh's rows, or null where the record holds them
     * @param intact   whether the replay has brought back everything the log held before the refresh
     * @throws IOException when the refresh cannot be put back; the table then keeps the rows it had
     */
    public void apply(final ReplayedRefresh replayed, final RefreshRowsFiles files, final String rowsRef,
                      final boolean intact) throws IOException {
        final LoggedRefresh refresh = replayed.refresh;
        catalog.getDynamicTableRefreshHistory().add(refresh.history);
        final Schema home = schema(refresh.database, refresh.schema);
        if (home == null || !home.hasDynamicTable(refresh.table)) {
            throw new IOException("the dynamic table " + replayed.describe() + " is not there");
        }
        final DynamicTable dynamicTable = home.getDynamicTable(refresh.table);
        dynamicTable.setReinitRequested(refresh.reinitRequested);
        if (refresh.kind == LoggedRefresh.FAILED) {
            return;
        }
        final boolean same = replayed.same && intact;
        try (InputStream rows = refresh.kind == LoggedRefresh.UNCHANGED ? null : rowsRef != null
                ? files.open(rowsRef) : new ByteArrayInputStream(refresh.change)) {
            putBack(dynamicTable, refresh, rows, intact
                && storage.nextRowIdentity() == refresh.nextRowIdentityPublished);
        } catch (final IOException | RuntimeException unread) {
            // The next refresh compares with what the table holds, and reads its query whole.
            readWholeNext(dynamicTable, refresh);
            throw unread;
        }
        dynamicTable.setLastRefreshedTime(refresh.dataTime);
        final DynamicTableLoggedTexts told = dynamicTable.getLoggedTexts();
        final String definitions = refresh.sameDefinitions ? told == null ? null : told.definitions()
            : refresh.definitions;
        final String session = refresh.sameSession ? told == null ? null : told.session() : refresh.session;
        dynamicTable.setLoggedTexts(new DynamicTableLoggedTexts(checkpoint, definitions, session));
        for (final Map.Entry<String, Instant> table : replayed.created.entrySet()) {
            dynamicTable.setInputCreatedTime(table.getKey(), table.getValue());
        }
        if (same) {
            follow(dynamicTable, replayed, definitions, session);
        } else {
            readWholeNext(dynamicTable, refresh);
        }
        final DynamicTableRefresh left = dynamicTable.lastRefresh();
        final String qualified = refresh.database + "." + refresh.schema + "." + refresh.table;
        if (!streams.streamsOver(StreamSourceType.DYNAMIC_TABLE, qualified).isEmpty()) {
            streams.trackDynamicTableRefresh(qualified, left.getRows(), left.getRowIds());
        }
        history.noteLoggedRefresh(refresh.history.getQueryId(), SnapshotSequence.current());
    }

    /**
     * Says which checkpoint the replayed records follow.
     *
     * @param number the number of the last checkpoint
     */
    public void after(final long number) {
        this.checkpoint = number;
    }

    private void putBack(final DynamicTable dynamicTable, final LoggedRefresh refresh, final InputStream rows,
                         final boolean identified) throws IOException {
        if (refresh.kind == LoggedRefresh.UNCHANGED) {
            final DynamicTableRefresh last = dynamicTable.lastRefresh();
            if (last == null) {
                throw new IOException("the table holds no refresh the logged one could keep the rows of");
            }
            DynamicTableRefreshRecorder.unchanged(dynamicTable, last, refresh.millis);
            return;
        }
        DynamicTableSharedCells.publish(config, dynamicTable,
            DynamicTableChangeRecord.read(dynamicTable, rows, identified), refresh.millis);
    }

    /** The table keeps what its next refresh compares and follows, as the refresh left it. */
    private static void follow(final DynamicTable dynamicTable, final ReplayedRefresh replayed,
                               final String definitions, final String session) {
        for (final Map.Entry<String, Map<Long, Long>> input : replayed.partitions.entrySet()) {
            dynamicTable.setInputPartitions(input.getKey(), input.getValue());
        }
        dynamicTable.setRefreshDefinitions(definitions);
        dynamicTable.setUpstreamRead(definitions == null ? null : replayed.behind);
        final boolean follows = session != null && (replayed.tableRead != null || replayed.upstreamRead != null);
        dynamicTable.setDeltaState(!follows ? null : new DynamicTableDeltaState(replayed.tableRead,
            replayed.upstreamRead, dynamicTable.lastRefresh().rowsVersion(), session, null, null, null));
    }

    /** The table's next refresh reads its query whole: every input counts as changed since this one. */
    private static void readWholeNext(final DynamicTable dynamicTable, final LoggedRefresh refresh) {
        dynamicTable.setDeltaState(null);
        dynamicTable.setRefreshDefinitions(null);
        dynamicTable.setUpstreamRead(null);
        for (final LoggedRefreshInput input : refresh.inputs) {
            dynamicTable.setInputPartitions(input.name, Collections.singletonMap(Long.valueOf(-1L),
                Long.valueOf(0L)));
        }
    }

    /** The schema of exactly these names, or null. */
    private Schema schema(final String database, final String schema) {
        for (final Database held : catalog.getAllDatabases()) {
            if (held.getName().equals(database)) {
                final List<Schema> schemas = held.getAllSchemas();
                for (final Schema one : schemas) {
                    if (one.getName().equals(schema)) {
                        return one;
                    }
                }
            }
        }
        return null;
    }
}
