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

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * An input of a dynamic table as the write-ahead log's record of a refresh names it: a table, a view with the tables
 * it reads, or a dynamic table. Each stored table is told with how many rows it held as the refresh read it and a hash
 * of a few of them, by which a replay tells that it holds the table as the refresh read it.
 */
final class LoggedRefreshInput {

    /** The kind DYNAMIC_TABLE_REFRESH_HISTORY names it by: TABLE, VIEW or DYNAMIC_TABLE. */
    final String kind;
    /** Its qualified name, which the dynamic table keeps its micro-partitions under. */
    final String name;
    /** Where a dynamic table lives and its name; null for a table and a view. */
    String database;
    String schema;
    String table;
    /** The stored tables read: a table itself, or those a view reads; empty for a dynamic table. */
    final List<String> tables = new ArrayList<String>();
    /** How many rows each held. */
    final List<Long> rows = new ArrayList<Long>();
    /** A hash of some of each one's rows. */
    final List<Integer> samples = new ArrayList<Integer>();

    LoggedRefreshInput(final String kind, final String name) {
        this.kind = kind;
        this.name = name;
    }

    void write(final DataOutputStream out) throws IOException {
        out.writeUTF(kind);
        out.writeUTF(name);
        out.writeBoolean(table != null);
        if (table != null) {
            out.writeUTF(database);
            out.writeUTF(schema);
            out.writeUTF(table);
        }
        out.writeInt(tables.size());
        for (int i = 0; i < tables.size(); i++) {
            out.writeUTF(tables.get(i));
            out.writeLong(rows.get(i).longValue());
            out.writeInt(samples.get(i).intValue());
        }
    }

    static LoggedRefreshInput read(final DataInputStream in) throws IOException {
        final String kind = in.readUTF();
        final LoggedRefreshInput input = new LoggedRefreshInput(kind, in.readUTF());
        if (in.readBoolean()) {
            input.database = in.readUTF();
            input.schema = in.readUTF();
            input.table = in.readUTF();
        }
        final int tables = in.readInt();
        for (int i = 0; i < tables; i++) {
            input.tables.add(in.readUTF());
            input.rows.add(Long.valueOf(in.readLong()));
            input.samples.add(Integer.valueOf(in.readInt()));
        }
        return input;
    }
}
