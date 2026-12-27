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


package dev.frostlake.persistence;

import dev.frostlake.storage.Row;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A {@link DatabaseCopy} as a stream of bytes: a header, the database's objects as the snapshot format's own classes
 * serialize, then each table's rows in batches, so that neither side holds a second copy of a large table while it
 * is written or read.
 */
final class DatabaseCopyFormat {

    /** "FLDC": what a stream that holds a copy begins with. */
    private static final int MAGIC = 0x464C4443;
    /** Every table with its rows. */
    private static final int WHOLE = 1;
    /** Each table with its rows or, where the reader said it holds them, with their number alone. */
    private static final int CHANGED = 2;
    /**
     * Each table with its rows or, where the secondary database held them before the refresh, with their number and
     * the table that held them: what a refresh's file beside the write-ahead log keeps.
     */
    private static final int LOGGED = 3;
    /** How many rows are written as one object. */
    private static final int BATCH = 1024;

    private DatabaseCopyFormat() {
    }

    /**
     * Writes a copy, whole where neither {@code held} nor {@code places} is given.
     *
     * @param held   the write marks of the tables whose rows the reader holds, which are left out, or null
     * @param places the tables of the secondary database that hold rows of the copy, by the rows' write mark, whose
     *               rows are left out, or null
     */
    static void write(final DatabaseCopy copy, final OutputStream stream, final Set<Long> held,
                      final Map<Long, TablePlace> places) throws IOException {
        final DataOutputStream out = new DataOutputStream(new BufferedOutputStream(stream));
        out.writeInt(MAGIC);
        out.writeInt(places != null ? LOGGED : held != null ? CHANGED : WHOLE);
        out.writeUTF(copy.sourceOrganization());
        out.writeUTF(copy.sourceAccount());
        out.writeUTF(copy.sourceDatabase());
        out.writeUTF(copy.sourceRun());
        out.writeLong(copy.sourceSequence());
        out.writeLong(copy.takenAt().getEpochSecond());
        out.writeInt(copy.takenAt().getNano());
        final List<CopiedTable> tables = copy.tables();
        out.writeInt(tables.size());
        out.flush();
        final ObjectOutputStream objects = new ObjectOutputStream(out);
        objects.writeObject(copy.database());
        for (final CopiedTable table : tables) {
            objects.writeUTF(table.schema());
            objects.writeUTF(table.table());
            objects.writeLong(table.writeMark());
            final List<Row> rows = table.rows();
            final List<Long> ids = table.ids();
            objects.writeInt(rows.size());
            if (places != null) {
                final TablePlace place = places.get(Long.valueOf(table.writeMark()));
                objects.writeBoolean(place != null);
                if (place != null) {
                    objects.writeUTF(place.schema());
                    objects.writeUTF(place.table());
                    continue;
                }
            } else if (held != null) {
                final boolean left = held.contains(Long.valueOf(table.writeMark()));
                objects.writeBoolean(left);
                if (left) {
                    continue;
                }
            }
            for (int from = 0; from < rows.size(); from += BATCH) {
                final int to = Math.min(rows.size(), from + BATCH);
                final ArrayList<ArrayList<Object>> batch = new ArrayList<ArrayList<Object>>(to - from);
                final long[] batchIds = new long[to - from];
                for (int i = from; i < to; i++) {
                    batch.add(new ArrayList<Object>(rows.get(i).getValues()));
                    batchIds[i - from] = ids.get(i).longValue();
                }
                objects.writeUnshared(batchIds);
                objects.writeUnshared(batch);
                // What the batch named is not named again: without this the stream remembers every value written.
                objects.reset();
            }
        }
        objects.flush();
    }

    static DatabaseCopy read(final InputStream stream, final ObjectInputFilter classes, final HeldReplica held,
                             final RowsInPlace inPlace) throws IOException {
        final DataInputStream in = new DataInputStream(new BufferedInputStream(stream));
        if (in.readInt() != MAGIC) {
            throw new IOException("The stream does not hold a copy of a database");
        }
        final int version = in.readInt();
        if (version != WHOLE && version != CHANGED && (version != LOGGED || inPlace == null)) {
            throw new IOException("A copy of a database written in format " + version + " cannot be read");
        }
        final String organization = in.readUTF();
        final String account = in.readUTF();
        final String database = in.readUTF();
        final String run = in.readUTF();
        final long sequence = in.readLong();
        final Instant takenAt = Instant.ofEpochSecond(in.readLong(), in.readInt());
        final int tableCount = in.readInt();
        final ObjectInputStream objects = new SavedObjectStream(in);
        if (classes != null) {
            objects.setObjectInputFilter(classes);
        }
        try {
            final DatabaseCopy copy = new DatabaseCopy(organization, account, database, run, sequence, takenAt,
                (DatabaseSnapshot) objects.readObject());
            for (int t = 0; t < tableCount; t++) {
                final String schema = objects.readUTF();
                final String table = objects.readUTF();
                final long writeMark = objects.readLong();
                final int count = objects.readInt();
                if (version != WHOLE && objects.readBoolean()) {
                    final CopiedTable standing;
                    if (version == LOGGED) {
                        standing = inPlace.rowsOf(new TablePlace(objects.readUTF(), objects.readUTF()));
                    } else {
                        standing = held == null || !run.equals(held.run()) ? null : held.table(writeMark);
                    }
                    if (standing == null || standing.rows().size() != count) {
                        throw new IOException("The copy of a database leaves out the rows of table " + schema + "."
                            + table + ", which are not held");
                    }
                    copy.add(new CopiedTable(schema, table, standing.rows(), standing.ids(), writeMark, true));
                    continue;
                }
                final List<Row> rows = new ArrayList<Row>(count);
                final List<Long> ids = new ArrayList<Long>(count);
                while (rows.size() < count) {
                    final long[] batchIds = (long[]) objects.readUnshared();
                    final List<?> batch = (List<?>) objects.readUnshared();
                    for (int i = 0; i < batch.size(); i++) {
                        rows.add(new Row(rowValues(batch.get(i))));
                        ids.add(Long.valueOf(batchIds[i]));
                    }
                }
                copy.add(new CopiedTable(schema, table, Collections.unmodifiableList(rows),
                    Collections.unmodifiableList(ids), writeMark, false));
            }
            return copy;
        } catch (final ClassNotFoundException | ClassCastException unreadable) {
            throw new IOException("The copy of a database cannot be read: " + unreadable.getMessage(), unreadable);
        }
    }

    /** What tells the state a copy is of from every other one: a digest of its objects and its tables' marks. */
    static String state(final DatabaseCopy copy) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException absent) {
            throw new IOException(absent);
        }
        final ObjectOutputStream objects = new ObjectOutputStream(new BufferedOutputStream(
            new DigestOutputStream(OutputStream.nullOutputStream(), digest)));
        objects.writeObject(copy.database());
        for (final CopiedTable table : copy.tables()) {
            objects.writeUTF(table.schema());
            objects.writeUTF(table.table());
            objects.writeLong(table.writeMark());
        }
        objects.flush();
        return Base64.getEncoder().encodeToString(digest.digest());
    }

    @SuppressWarnings("unchecked")
    private static List<Object> rowValues(final Object batchRow) {
        return (List<Object>) batchRow;
    }
}
