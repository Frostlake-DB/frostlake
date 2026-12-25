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

import dev.frostlake.metastore.model.DynamicTableDeltaState;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.storage.TableRowsState;

import java.time.Instant;
import java.util.List;

/**
 * What a refresh of a dynamic table found before it computes anything: whether it follows the change of the table's
 * input or reads the table's query whole, and why; the input's rows as they stand, which the refresh reads and the
 * next one compares; and, for a refresh by change, which of the input's rows went and came since the last refresh.
 */
final class DynamicTableRefreshLook {

    /** Where the refresh read its inputs, for one the write-ahead log keeps as what it publishes; else null. */
    LoggedRefreshLook logged;
    /** When the refresh started. */
    Instant start;
    /** Why the refresh reinitializes the table, or null where it does not. */
    String reinitReason;
    /** The table's last refresh where nothing the table reads changed since, or null where something did. */
    DynamicTableRefresh unchanged;
    /** Whether a refresh that found nothing changed keeps the rows held as they are, reading none. */
    boolean keepsRows;
    /** How the query is refreshed by change, or null where its shape is not one the rule follows. */
    DeltaRefreshShape shape;
    /** Why the refresh reads the query whole, or null where it follows the change of the input. */
    String wholeBecause;
    /** What the last refresh kept for this one, or null. */
    DynamicTableDeltaState state;
    /** The rows of the table the query reads, as they stand; null where it reads none or they are not taken. */
    TableRowsState tableNow;
    /** How many times the table the query reads had been written when {@link #tableNow} was taken. */
    long inputWrites;
    /** The last refresh of the dynamic table the query reads; null where it reads none. */
    DynamicTableRefresh upstreamNow;
    /** The session parameters the refresh runs under. */
    String session;
    /** Whether a comparison of two whole lists of rows is left to the computation, which then sets what follows. */
    boolean comparesLater;
    /** The places, in the input as the last refresh read it and rising, of the rows that went. */
    int[] removed;
    /** The places, in the input as it stands and rising, of the rows that came. */
    int[] added;
    /** How many input rows the refresh handed to the query, read to map the table's rows, and keys computed. */
    long rowsRead;
    long rowsMapped;
    long keys;

    /** The name the statement found the table by. */
    String named;
    /** The moment the table's data is as of once the refresh is published. */
    Instant dataTime;
    /**
     * What a refresh by change computes from beside the input's rows, as the look found them, so that the
     * computation reads nothing of the table that a later refresh replaces: the table's last refresh, the rows it
     * is compared with, the micro-partition of each, and the columns of its input.
     */
    DynamicTableRefresh last;
    List<List<Object>> image;
    List<Long> imagePartitions;
    List<TableColumn> inputColumns;
    /** What the query reads beside its inputs' rows, as the look found it; null where it is not repeatable. */
    String definitions;
    /** The inputs' micro-partitions as the look found them; null where the refresh reads them as it publishes. */
    DynamicTableInputsRead inputsRead;
    /** Whether the refresh was computed with the engine let go. */
    boolean computedBeside;
    /** Why what was computed with the engine let go is discarded, or null where it stands. */
    String lapse;
    /** Whether the refresh looked at again after {@link #lapse} computes holding the engine. */
    boolean lapseHolds;

    /** How long the look held the engine, the computation ran and the refresh waited to hold the engine again. */
    long lookNanos;
    long computeNanos;
    long waitNanos;
    /** The clock's reading when the engine was held again. */
    long heldAgainAt;

    /** Whether the refresh follows the change of the table's input. */
    boolean byChange() {
        return wholeBecause == null;
    }
}
