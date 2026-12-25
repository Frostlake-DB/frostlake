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

import dev.frostlake.metastore.model.DynamicTableRefreshInput;
import dev.frostlake.metastore.model.DynamicTableRefreshRecord;
import dev.frostlake.metastore.model.RefreshTrigger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * One refresh of a dynamic table as the write-ahead log keeps it: the table, the refresh's row of the history, the
 * moment its data is as of, the inputs it read, and what it changed (see {@link DynamicTableChangeRecord}) - in the
 * record itself, or in a file beside the log.
 */
final class LoggedRefresh {

    /** A refresh that kept the rows held. */
    static final byte UNCHANGED = 0;
    /** A refresh that put rows in place. */
    static final byte CHANGED = 1;
    /** A refresh that failed on a row, or could not reinitialize the table: the history lists it, the rows stay. */
    static final byte FAILED = 2;

    private static final byte FORMAT = 1;
    private static final byte NONE = 0;
    private static final byte SAME = 1;
    private static final byte TOLD = 2;

    byte kind;
    /** Where the table lived as the refresh was published, and its name. */
    String database;
    String schema;
    String table;
    /** The refresh's row of DYNAMIC_TABLE_REFRESH_HISTORY. */
    DynamicTableRefreshRecord history;
    /** Whether the next refresh is to reinitialize the table. */
    boolean reinitRequested;
    /** The moment the table's data is as of. */
    Instant dataTime;
    /** When the refresh was put in place, which a read at a past time compares. */
    long millis;
    /** What the refresh read, as its look found it. */
    final List<LoggedRefreshInput> inputs = new ArrayList<LoggedRefreshInput>();
    /** The identity the engine's next stored row was to take at the look. */
    long nextRowIdentity;
    /** The same at the publication. */
    long nextRowIdentityPublished;
    /** Whether the log held at the look and the publication everything the engine held. */
    boolean certain;
    /** The definitions the query read, or null; {@link #sameDefinitions} where the record before told them. */
    String definitions;
    boolean sameDefinitions;
    /** The name of the one relation the table follows the change of, or null where the next refresh reads whole. */
    String follows;
    /** The session parameters it was followed under; {@link #sameSession} where the record before told them. */
    String session;
    boolean sameSession;
    /** Where the record does not name a file for them, the bytes {@link DynamicTableChangeRecord} wrote; else null. */
    byte[] change;

    byte[] toBytes() throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(FORMAT);
        out.writeByte(kind);
        out.writeUTF(database);
        out.writeUTF(schema);
        out.writeUTF(table);
        writeHistory(out, history);
        out.writeBoolean(reinitRequested);
        if (kind != FAILED) {
            writeInstant(out, dataTime);
            out.writeLong(millis);
            out.writeInt(inputs.size());
            for (final LoggedRefreshInput input : inputs) {
                input.write(out);
            }
            out.writeLong(nextRowIdentity);
            out.writeLong(nextRowIdentityPublished);
            out.writeBoolean(certain);
            writeTold(out, definitions, sameDefinitions);
            writeText(out, follows);
            writeTold(out, session, sameSession);
            out.writeBoolean(change != null);
            if (change != null) {
                out.writeInt(change.length);
                out.write(change);
            }
        }
        out.flush();
        return bytes.toByteArray();
    }

    static LoggedRefresh of(final byte[] bytes) throws IOException {
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        final byte format = in.readByte();
        if (format != FORMAT) {
            throw new IOException("a refresh logged in the unknown format " + format);
        }
        final LoggedRefresh refresh = new LoggedRefresh();
        refresh.kind = in.readByte();
        refresh.database = in.readUTF();
        refresh.schema = in.readUTF();
        refresh.table = in.readUTF();
        refresh.history = readHistory(in);
        refresh.reinitRequested = in.readBoolean();
        if (refresh.kind != FAILED) {
            refresh.dataTime = readInstant(in);
            refresh.millis = in.readLong();
            final int inputs = in.readInt();
            for (int i = 0; i < inputs; i++) {
                refresh.inputs.add(LoggedRefreshInput.read(in));
            }
            refresh.nextRowIdentity = in.readLong();
            refresh.nextRowIdentityPublished = in.readLong();
            refresh.certain = in.readBoolean();
            byte told = in.readByte();
            refresh.sameDefinitions = told == SAME;
            refresh.definitions = told == TOLD ? readText(in) : null;
            refresh.follows = readText(in);
            told = in.readByte();
            refresh.sameSession = told == SAME;
            refresh.session = told == TOLD ? readText(in) : null;
            if (in.readBoolean()) {
                refresh.change = new byte[in.readInt()];
                in.readFully(refresh.change);
            }
        }
        return refresh;
    }

    private static void writeHistory(final DataOutputStream out, final DynamicTableRefreshRecord record)
            throws IOException {
        out.writeUTF(record.getDatabase());
        out.writeUTF(record.getSchema());
        out.writeUTF(record.getTable());
        writeText(out, record.getTargetLag());
        writeInstant(out, record.getGraphValidFrom());
        out.writeUTF(record.getTrigger().name());
        out.writeUTF(record.getAction());
        out.writeUTF(record.getQueryId());
        writeInstant(out, record.getStart());
        writeInstant(out, record.getEnd());
        final long[] changed = record.getChanged();
        out.writeInt(changed.length);
        for (final long number : changed) {
            out.writeLong(number);
        }
        writeText(out, record.getWarehouse());
        out.writeInt(record.getInputs().size());
        for (final DynamicTableRefreshInput input : record.getInputs()) {
            out.writeUTF(input.getKind());
            out.writeUTF(input.getName());
            out.writeLong(input.getAddedPartitions());
            out.writeLong(input.getRegisteredRows());
            out.writeLong(input.getRemovedPartitions());
            out.writeLong(input.getUnregisteredRows());
        }
        writeText(out, record.getDependency());
        writeInstant(out, record.getDependencyTimestamp());
        writeText(out, record.getFailureCode());
        writeText(out, record.getFailureMessage());
        writeText(out, record.getReinitReason());
    }

    private static DynamicTableRefreshRecord readHistory(final DataInputStream in) throws IOException {
        final String database = in.readUTF();
        final String schema = in.readUTF();
        final String table = in.readUTF();
        final String targetLag = readText(in);
        final Instant graphValidFrom = readInstant(in);
        final RefreshTrigger trigger = RefreshTrigger.valueOf(in.readUTF());
        final String action = in.readUTF();
        final String queryId = in.readUTF();
        final Instant start = readInstant(in);
        final Instant end = readInstant(in);
        final long[] changed = new long[in.readInt()];
        for (int i = 0; i < changed.length; i++) {
            changed[i] = in.readLong();
        }
        final String warehouse = readText(in);
        final List<DynamicTableRefreshInput> inputs = new ArrayList<DynamicTableRefreshInput>();
        final int changedInputs = in.readInt();
        for (int i = 0; i < changedInputs; i++) {
            final String kind = in.readUTF();
            final String name = in.readUTF();
            final long added = in.readLong();
            final long registered = in.readLong();
            final long removed = in.readLong();
            inputs.add(new DynamicTableRefreshInput(kind, name, added, registered, removed, in.readLong()));
        }
        final String dependency = readText(in);
        final DynamicTableRefreshRecord record = new DynamicTableRefreshRecord(database, schema, table, targetLag,
            graphValidFrom, trigger, action, queryId, start, end, changed, warehouse, inputs, dependency,
            readInstant(in));
        final String failureCode = readText(in);
        final String failureMessage = readText(in);
        if (failureCode != null) {
            record.failed(failureCode, failureMessage);
        }
        final String reinitReason = readText(in);
        return reinitReason == null ? record : record.reinitialized(reinitReason);
    }

    private static void writeTold(final DataOutputStream out, final String text, final boolean same)
            throws IOException {
        out.writeByte(same ? SAME : text == null ? NONE : TOLD);
        if (!same && text != null) {
            writeText(out, text);
        }
    }

    /** A text of any length, or none. */
    private static void writeText(final DataOutputStream out, final String text) throws IOException {
        final byte[] bytes = text == null ? null : text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes == null ? -1 : bytes.length);
        if (bytes != null) {
            out.write(bytes);
        }
    }

    private static String readText(final DataInputStream in) throws IOException {
        final int length = in.readInt();
        if (length < 0) {
            return null;
        }
        final byte[] bytes = new byte[length];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeInstant(final DataOutputStream out, final Instant instant) throws IOException {
        out.writeBoolean(instant != null);
        if (instant != null) {
            out.writeLong(instant.getEpochSecond());
            out.writeInt(instant.getNano());
        }
    }

    private static Instant readInstant(final DataInputStream in) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        final long second = in.readLong();
        return Instant.ofEpochSecond(second, in.readInt());
    }
}
