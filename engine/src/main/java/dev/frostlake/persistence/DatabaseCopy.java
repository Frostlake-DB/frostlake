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

import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputFilter;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One database's state, taken whole at one moment: what a refresh of a secondary database carries from its primary.
 * It holds the objects of the database that replicate, as a snapshot of the engine's state holds them, and the rows
 * each of its tables held at that moment; nothing of the account around the database, and none of the privileges
 * granted on what it holds.
 *
 * <p>A copy never changes once taken, so one copy may be applied to any number of secondary databases. Handed over
 * inside one process it holds the primary's own row objects (see {@link CopiedTable}); {@link #writeTo} writes all
 * of it to a stream, and {@link #readFrom} reads such a stream back into a copy that holds rows of its own, for a
 * transport between processes.
 */
public final class DatabaseCopy {

    private final String sourceOrganization;
    private final String sourceAccount;
    private final String sourceDatabase;
    private final String sourceRun;
    private final long sourceSequence;
    private final Instant takenAt;
    private final DatabaseSnapshot database;
    private final Map<String, CopiedTable> tables = new LinkedHashMap<String, CopiedTable>();
    private long heldNanos;
    private String state;

    /**
     * @param sourceOrganization the primary's organization
     * @param sourceAccount      the primary's account
     * @param sourceDatabase     the primary database's name, as stored
     * @param sourceRun          what tells one run of the primary's engine from another: write marks compare only
     *                           within one run
     * @param sourceSequence     the copy's place among the copies that run of the engine gave: a later moment's
     *                           is greater
     * @param takenAt            the copy's moment
     * @param database           the database's objects
     */
    DatabaseCopy(final String sourceOrganization, final String sourceAccount, final String sourceDatabase,
                 final String sourceRun, final long sourceSequence, final Instant takenAt,
                 final DatabaseSnapshot database) {
        this.sourceOrganization = sourceOrganization;
        this.sourceAccount = sourceAccount;
        this.sourceDatabase = sourceDatabase;
        this.sourceRun = sourceRun;
        this.sourceSequence = sourceSequence;
        this.takenAt = takenAt;
        this.database = database;
    }

    /** The primary's organization. */
    public String sourceOrganization() {
        return sourceOrganization;
    }

    /** The primary's account. */
    public String sourceAccount() {
        return sourceAccount;
    }

    /** The primary database's name, as its catalog stores it. */
    public String sourceDatabase() {
        return sourceDatabase;
    }

    /** What tells one run of the primary's engine from another. */
    public String sourceRun() {
        return sourceRun;
    }

    /** The copy's place among the copies its run of the primary's engine gave: a later moment's is greater. */
    public long sourceSequence() {
        return sourceSequence;
    }

    /** The moment the copy is of. */
    public Instant takenAt() {
        return takenAt;
    }

    /** The database's objects, as a snapshot of the engine's state holds them. */
    DatabaseSnapshot database() {
        return database;
    }

    /** Adds a table's rows. */
    void add(final CopiedTable table) {
        tables.put(key(table.schema(), table.table()), table);
    }

    /** Takes a table's rows out: the table does not replicate. */
    void remove(final String schema, final String table) {
        tables.remove(key(schema, table));
    }

    /**
     * The rows of one table.
     *
     * @param schema the table's schema, as stored
     * @param table  the table's name, as stored
     * @return the rows, or null where the copy holds no such table
     */
    public CopiedTable table(final String schema, final String table) {
        return tables.get(key(schema, table));
    }

    /** Every table's rows, in the order the copy took them. */
    public List<CopiedTable> tables() {
        return Collections.unmodifiableList(new ArrayList<CopiedTable>(tables.values()));
    }

    /** How many rows the copy holds, over all of its tables. */
    public long rowCount() {
        long count = 0;
        for (final CopiedTable table : tables.values()) {
            count += table.rows().size();
        }
        return count;
    }

    /** The names of the schemas the copy holds, in the primary's order. */
    public List<String> schemaNames() {
        final List<String> names = new ArrayList<String>();
        for (final SchemaSnapshot schema : database.schemas) {
            names.add(schema.name);
        }
        return names;
    }

    /** For how long the primary's engine was held to take the copy, in nanoseconds; 0 for a copy read from a stream. */
    public long heldNanos() {
        return heldNanos;
    }

    /**
     * Records for how long the primary's engine was held to take the copy.
     *
     * @param nanos the time, in nanoseconds
     */
    public void noteHeld(final long nanos) {
        this.heldNanos = nanos;
    }

    /**
     * Writes the whole copy to a stream, which {@link #readFrom} reads back.
     *
     * @param out the stream, left open
     * @throws IOException when the stream cannot be written
     */
    public void writeTo(final OutputStream out) throws IOException {
        DatabaseCopyFormat.write(this, out, null, null);
    }

    /**
     * {@link #writeTo(OutputStream)} for a reader that holds some of the rows: a table whose write mark it named is
     * written without them.
     *
     * @param out  the stream, left open
     * @param held the write marks of the tables whose rows the reader holds from this run of the engine
     * @throws IOException when the stream cannot be written
     */
    public void writeTo(final OutputStream out, final Set<Long> held) throws IOException {
        DatabaseCopyFormat.write(this, out, held, null);
    }

    /**
     * {@link #writeTo(OutputStream)} for the file a refresh leaves beside the write-ahead log: a table whose rows
     * the secondary database holds already is written without them, and names the table that holds them.
     *
     * @param out    the stream, left open
     * @param places the tables of the secondary database that hold rows of the copy, by the rows' write mark, or
     *               null to write all rows
     * @throws IOException when the stream cannot be written
     */
    void writeLogged(final OutputStream out, final Map<Long, TablePlace> places) throws IOException {
        DatabaseCopyFormat.write(this, out, null, places);
    }

    /**
     * Reads what {@link #writeLogged} wrote.
     *
     * @param in      the stream, left open
     * @param inPlace the rows the secondary database holds as the refresh is applied again
     * @return the copy
     * @throws IOException when the stream cannot be read, holds no copy or leaves out rows that are not held
     */
    static DatabaseCopy readLogged(final InputStream in, final RowsInPlace inPlace) throws IOException {
        return DatabaseCopyFormat.read(in, null, null, inPlace);
    }

    /**
     * Draws what tells the state this copy is of from every other state of the database in this run of its engine:
     * two copies it is the same for hold the same objects and the same rows.
     *
     * @return the state
     * @throws IOException never: nothing is written
     */
    public String drawState() throws IOException {
        return DatabaseCopyFormat.state(this);
    }

    /** The state {@link #noteState} noted, or null where none was told. */
    public String state() {
        return state;
    }

    /**
     * Notes the state a copy read from a stream is of, as the engine that took it drew it.
     *
     * @param told the state, or null
     */
    public void noteState(final String told) {
        this.state = told;
    }

    /**
     * Reads a copy a stream holds, as {@link #writeTo} wrote it. Its rows are the copy's own.
     *
     * @param in the stream, left open
     * @return the copy
     * @throws IOException when the stream cannot be read or holds no copy
     */
    public static DatabaseCopy readFrom(final InputStream in) throws IOException {
        return DatabaseCopyFormat.read(in, null, null, null);
    }

    /**
     * {@link #readFrom(InputStream)} of a stream another process sent, which may hold objects of certain classes
     * only and leave out the rows this side holds.
     *
     * @param in      the stream, left open
     * @param classes what refuses every other class before an object of it is made
     * @param held    the rows held, whose marks the sender was told, or null
     * @return the copy
     * @throws IOException when the stream cannot be read or holds no copy
     */
    public static DatabaseCopy readFrom(final InputStream in, final ObjectInputFilter classes, final HeldReplica held)
            throws IOException {
        return DatabaseCopyFormat.read(in, classes, held, null);
    }

    private static String key(final String schema, final String table) {
        return schema + '\u0000' + table;
    }
}
