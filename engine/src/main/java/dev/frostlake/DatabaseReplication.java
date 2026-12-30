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


package dev.frostlake;

import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.DatabaseReader;
import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.metastore.GrantNames;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.FileFormat;
import dev.frostlake.metastore.model.MaterializedView;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Sequence;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.View;
import dev.frostlake.persistence.AppliedRefresh;
import dev.frostlake.persistence.BuiltReplica;
import dev.frostlake.persistence.CopiedTable;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.persistence.DatabaseCopyLook;
import dev.frostlake.persistence.HeldReplica;
import dev.frostlake.persistence.PersistenceManager;
import dev.frostlake.persistence.ReplicaRefreshFiles;
import dev.frostlake.persistence.ReplicaRefreshListener;
import dev.frostlake.persistence.ReplicaRefreshOutcome;
import dev.frostlake.persistence.RowsInPlace;
import dev.frostlake.persistence.TablePlace;
import dev.frostlake.replication.EngineAside;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.transaction.EngineLockRelease;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * How an engine gives a copy of one of its databases and takes one into a secondary database: what is held when.
 *
 * <p><b>A copy</b> ({@link #copyOf}) holds the engine for a look that takes references only - the database's
 * objects and each table's row list as it stands - and makes the copy of them holding nothing. The look shares the
 * engine, so queries run beside it, and holds beside that what keeps every statement that applies rows or changes
 * an object from being part-way while it runs (see {@link #lookedAlone}); what a transaction has not committed is
 * in no table's rows. A thread that runs a
 * statement of another engine lets that engine go first where it may, and where it may not it waits for this one
 * no longer than {@code replication.copyWaitMillis}: two engines that refresh from each other never wait for each
 * other for good.
 *
 * <p><b>A refresh</b> ({@link #apply}) builds the secondary database's new content beside the one that stands,
 * holding nothing where its statement may let the engine go, and holds the engine alone only to put it in place: a
 * statement of another session runs before that or after it, and reads the content from before the refresh or the
 * refreshed one. A refresh that fails before it holds the engine again leaves the database as it was. On an engine
 * that keeps a write-ahead log the applied copy is written to a file beside the log first, and the log's record of
 * it is appended under the same hold as the content is put in place.
 */
final class DatabaseReplication {

    private final DatabaseEngine engine;
    /** Which copy each secondary database's content in place was made of, by the database's own name. */
    private final Map<String, ReplicaIdentities> identities = new ConcurrentHashMap<String, ReplicaIdentities>();
    /**
     * The secondary databases that lack a refresh the log holds, which the replay could not apply. What the log says
     * of them next is read over another content than it was written over, unless it brings every row itself.
     */
    private final Set<String> lacking = ConcurrentHashMap.newKeySet();
    private volatile ReplicaRefreshListener listener;
    /** What the last refresh of each secondary database did, by the database's name. */
    private final Map<String, ReplicaRefreshOutcome> outcomes = new ConcurrentHashMap<String, ReplicaRefreshOutcome>();

    DatabaseReplication(final DatabaseEngine engine) {
        this.engine = engine;
    }

    ReplicaRefreshOutcome lastOutcome(final String databaseName) {
        return outcomes.get(databaseName);
    }

    void listen(final ReplicaRefreshListener told) {
        this.listener = told;
    }

    /**
     * A copy of one database of this engine, of one moment.
     *
     * @param databaseName the database's stored name
     * @return the copy
     */
    DatabaseCopy copyOf(final String databaseName) {
        final long[] held = new long[1];
        final DatabaseCopyLook look;
        if (engine.heldByCurrentThread()) {
            // A database replicated into its own account: the refreshing statement holds this very engine.
            look = looked(databaseName, held);
        } else {
            final EngineLockRelease aside = EngineAside.ofStatement();
            if (aside != null) {
                aside.release();
                final DatabaseReader displaced = DatabaseReads.bind(null);
                try {
                    look = lookedAlone(databaseName, held);
                } finally {
                    DatabaseReads.restore(displaced);
                    aside.reacquire();
                }
            } else {
                look = lookedWithin(databaseName, held);
            }
        }
        final ReplicaRefreshListener told = listener;
        if (told != null) {
            told.copyLooked(databaseName);
        }
        final DatabaseCopy copy = engine.persistence().copyOf(look, engine.lifetime());
        copy.noteHeld(held[0]);
        return copy;
    }

    private DatabaseCopyLook looked(final String databaseName, final long[] held) {
        final long from = System.nanoTime();
        try {
            return engine.persistence().lookAtDatabase(engine.getCatalog(), engine.getStorageEngine(), databaseName);
        } finally {
            held[0] = System.nanoTime() - from;
        }
    }

    /**
     * The look by a thread that holds nothing of the engine. Under the engine's locks it reads as a request that
     * reads holding the engine's data does: it shares the engine, all of the data, every database it reaches, and
     * the rows of every table, stream and dynamic table of the database, each from before it takes anything of it
     * to the end of the look (see {@link dev.frostlake.persistence.PersistenceManager#lookAtDatabase}). What such a
     * request reads of several tables is of one moment, in both lock modes, and so is the look:
     *
     * <ul>
     * <li>where sessions apply their changes one at a time, a statement that applies rows or changes an object
     * holds the engine alone, and waits for the look as the look waits for it;</li>
     * <li>where they apply beside each other, a statement holds alone the rows of every table it writes - or all of
     * the data - before it writes any of them, and a statement that changes an object of the database holds the
     * database alone; the look shares them. A table the look has taken stays as it was taken until the look ends,
     * so at its end every table stands as the look took it: the copy is of that moment, and a statement that writes
     * two tables is in it whole or not at all.</li>
     * </ul>
     *
     * <p>Queries run beside it in both modes. An engine whose statements run on its monitor is held alone.
     */
    private DatabaseCopyLook lookedAlone(final String databaseName, final long[] held) {
        final ExclusiveEngineLock lock = engine.requestLock();
        if (lock != null && lock.acquireShared()) {
            try {
                return looked(databaseName, held);
            } finally {
                lock.releaseShared();
            }
        }
        final ExclusiveEngineLock alone = engine.holdAlone();
        try {
            synchronized (engine) {
                return looked(databaseName, held);
            }
        } finally {
            DatabaseEngine.letAlone(alone);
        }
    }

    /**
     * The look on a thread of its own, waited for no longer than the configured time: the calling thread may hold
     * another engine, whose statement may be waiting for this one's.
     */
    private DatabaseCopyLook lookedWithin(final String databaseName, final long[] held) {
        final DatabaseCopyLook[] taken = new DatabaseCopyLook[1];
        final RuntimeException[] failed = new RuntimeException[1];
        final CountDownLatch done = new CountDownLatch(1);
        final Thread looking = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    taken[0] = lookedAlone(databaseName, held);
                } catch (final RuntimeException refused) {
                    failed[0] = refused;
                } finally {
                    done.countDown();
                }
            }
        }, "frostlake-replication-copy");
        looking.setDaemon(true);
        looking.start();
        final long wait = engine.getConfig().getReplicationCopyWaitMillis();
        try {
            if (!done.await(wait, TimeUnit.MILLISECONDS)) {
                throw new RuntimeException("Database '" + databaseName + "' could not be read for a refresh: its"
                    + " account was not free within " + wait + " milliseconds.");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("The refresh was interrupted while it waited to read database '"
                + databaseName + "'.");
        }
        if (failed[0] != null) {
            throw failed[0];
        }
        return taken[0];
    }

    /**
     * Replaces a secondary database's content by a copy of its primary.
     *
     * @param databaseName the secondary database's stored name
     * @param copy         the copy
     * @return what the refresh did
     */
    ReplicaRefreshOutcome apply(final String databaseName, final DatabaseCopy copy) {
        return apply(databaseName, copy, null);
    }

    /**
     * {@link #apply(String, DatabaseCopy)}, giving what the copy brings the identities a former run of the engine
     * gave it: the write-ahead log's replay of a refresh.
     *
     * @param databaseName the secondary database's stored name
     * @param copy         the copy
     * @param given        the identities to give, by the primary's; null to keep the database's own and draw the rest
     * @return what the refresh did
     */
    ReplicaRefreshOutcome apply(final String databaseName, final DatabaseCopy copy,
                                final Map<String, String> given) {
        final Catalog catalog = engine.getCatalog();
        final PersistenceManager persistence = engine.persistence();
        final boolean holds = engine.heldByCurrentThread();
        if (holds && !engine.replays() && !engine.holdsAloneNow()) {
            throw new IllegalStateException("A secondary database is refreshed by a statement that holds the engine"
                + " alone");
        }
        final Database standing = catalog.findDatabase(databaseName);
        if (standing == null) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Database", databaseName));
        }
        final String owner = standing.getOwner();
        final Map<String, String> remembered = given != null ? given : standing.getReplicaIdentities();
        final EngineLockRelease aside = holds && !engine.getTransactionManager().hasActiveTransaction()
            ? EngineAside.ofStatement() : null;
        final ReplicaRefreshFiles files = engine.replays() ? null : engine.replicaFiles();
        final ReplicaIdentities base = files == null ? null : loggedOver(databaseName, standing, copy);
        // What the refresh changes of the tracked tables is told beside the engine where the tables can be noted under
        // the statement's hold, and under the hold that puts the content in place otherwise.
        final RefreshedTables noted = holds ? new RefreshedTables(standing, engine.getStorageEngine()) : null;
        final long buildFrom = System.nanoTime();
        final BuiltReplica built;
        Path written = null;
        DatabaseReader displaced = null;
        if (aside != null) {
            aside.release();
            displaced = DatabaseReads.bind(null);
        }
        try {
            built = persistence.buildReplica(copy, databaseName, catalog, engine.getStorageEngine(), remembered,
                owner);
            if (noted != null) {
                noted.compare(built, sameRows(databaseName, standing, copy, built));
            }
            if (files != null) {
                written = files.write(copy, built.identities(), base == null ? null : base.places);
            }
            final ReplicaRefreshListener told = listener;
            if (told != null) {
                told.built(databaseName);
            }
        } catch (final IOException unwritten) {
            throw unwritten(databaseName, unwritten);
        } finally {
            if (aside != null) {
                DatabaseReads.restore(displaced);
                aside.reacquire();
            }
        }
        final long builtNanos = System.nanoTime() - buildFrom;
        long heldNanos = putAlone(databaseName, standing, copy, built, noted, files, written, base);
        if (heldNanos < 0) {
            // Another session's refresh replaced the rows the file names, so all of them are written.
            files.discard(written);
            if (aside != null) {
                aside.release();
                displaced = DatabaseReads.bind(null);
            }
            try {
                written = files.write(copy, built.identities(), null);
            } catch (final IOException unwritten) {
                throw unwritten(databaseName, unwritten);
            } finally {
                if (aside != null) {
                    DatabaseReads.restore(displaced);
                    aside.reacquire();
                }
            }
            heldNanos = putAlone(databaseName, standing, copy, built, noted, files, written, null);
        }
        final ReplicaRefreshListener told = listener;
        if (told != null) {
            told.swapped(databaseName);
        }
        final ReplicaRefreshOutcome outcome = new ReplicaRefreshOutcome(built.tableCount(), built.rowsShared(),
            built.rowsCopied(), builtNanos, heldNanos, !holds || aside != null);
        outcomes.put(databaseName, outcome);
        return outcome;
    }

    private static RuntimeException unwritten(final String databaseName, final IOException failed) {
        return new RuntimeException("The refresh of database '" + databaseName + "' could not be written beside"
            + " the write-ahead log: " + failed.getMessage(), failed);
    }

    /**
     * Applies a refresh the write-ahead log holds: the replay of its record, over the content the database held when
     * the refresh was applied first.
     *
     * @param databaseName the secondary database's stored name
     * @param ref          the file the record names
     * @throws IOException when the file cannot be read, or names rows the database does not hold
     */
    void applyLogged(final String databaseName, final String ref) throws IOException {
        // Until it is applied: what fails here leaves the database without it.
        final boolean lacked = !lacking.add(databaseName);
        final AppliedRefresh applied = engine.replicaFiles().read(ref, new RowsInPlace() {
            @Override
            public CopiedTable rowsOf(final TablePlace place) throws IOException {
                if (lacked) {
                    throw new IOException("It leaves out rows a refresh before it brought, which could not be"
                        + " applied");
                }
                final TableStorage storage = engine.getStorageEngine().getSharedTableStorage(
                    QualifiedName.key(databaseName, place.schema(), place.table()));
                if (storage == null) {
                    return null;
                }
                final TableRowsState rows = storage.rowsState();
                return new CopiedTable(place.schema(), place.table(), rows.rows(), rows.ids(), 0, true);
            }
        });
        apply(databaseName, applied.copy(), applied.identities());
        lacking.remove(databaseName);
    }

    /** For each storage a refresh brings whose rows the database holds already, the storage that holds them. */
    private Map<TableStorage, TableStorage> sameRows(final String databaseName, final Database standing,
                                                     final DatabaseCopy copy, final BuiltReplica built) {
        final Map<TableStorage, TableStorage> same = new IdentityHashMap<TableStorage, TableStorage>();
        final ReplicaIdentities inPlace = identities.get(databaseName);
        if (inPlace == null || inPlace.database != standing || !inPlace.sourceRun.equals(copy.sourceRun())) {
            return same;
        }
        for (final CopiedTable table : copy.tables()) {
            final WeakReference<TableStorage> kept = inPlace.storages.get(Long.valueOf(table.writeMark()));
            final TableStorage brought = built.storageOf(QualifiedName.key(databaseName, table.schema(),
                table.table()));
            if (kept != null && kept.get() != null && brought != null) {
                same.put(brought, kept.get());
            }
        }
        return same;
    }

    /** What the database holds of the copy already, or null where a restart might not find it held. */
    private ReplicaIdentities loggedOver(final String databaseName, final Database standing,
                                         final DatabaseCopy copy) {
        final ReplicaIdentities inPlace = identities.get(databaseName);
        return inPlace == null || inPlace.database != standing || !inPlace.sourceRun.equals(copy.sourceRun())
            || lacking.contains(databaseName) ? null : inPlace;
    }

    /** Whether each table whose rows a refresh's file leaves out still holds them where the file says. */
    private boolean standsAs(final ReplicaIdentities base, final String databaseName, final DatabaseCopy copy) {
        for (final CopiedTable table : copy.tables()) {
            final Long mark = Long.valueOf(table.writeMark());
            final TablePlace place = base.places.get(mark);
            if (place == null) {
                continue;
            }
            final TableStorage storage = engine.getStorageEngine().getSharedTableStorage(
                QualifiedName.key(databaseName, place.schema(), place.table()));
            if (storage == null || base.storages.get(mark).get() != storage) {
                return false;
            }
        }
        return true;
    }

    /**
     * Holds the engine alone and puts built content in place.
     *
     * @param base what the refresh's file leaves out, or null where it holds every row
     * @return for how long the engine was held, in nanoseconds; -1 where nothing was done because the rows the file
     *         leaves out are not in place any more
     */
    private long putAlone(final String databaseName, final Database standing, final DatabaseCopy copy,
                          final BuiltReplica built, final RefreshedTables noted, final ReplicaRefreshFiles files,
                          final Path written, final ReplicaIdentities base) {
        final ExclusiveEngineLock alone = engine.heldByCurrentThread() || engine.replays() ? null
            : engine.holdAlone();
        try {
            synchronized (engine) {
                final long from = System.nanoTime();
                return put(databaseName, standing, copy, built, noted, files, written, base)
                    ? System.nanoTime() - from : -1;
            }
        } catch (final RuntimeException refused) {
            if (files != null && written != null) {
                files.discard(written);
            }
            throw refused;
        } finally {
            DatabaseEngine.letAlone(alone);
        }
    }

    /** What the content just put in a secondary database's place was made of. */
    private static ReplicaIdentities identitiesOf(final Database replica, final DatabaseCopy copy,
                                                  final BuiltReplica built) {
        final ReplicaIdentities made = new ReplicaIdentities(replica, copy.sourceRun(), copy.sourceSequence(),
            copy.state(), replica.getOwner());
        for (final CopiedTable table : copy.tables()) {
            final TableStorage storage = built.storageOf(QualifiedName.key(replica.getName(), table.schema(),
                table.table()));
            if (storage != null) {
                made.storages.put(Long.valueOf(table.writeMark()), new WeakReference<TableStorage>(storage));
                made.places.put(Long.valueOf(table.writeMark()), new TablePlace(table.schema(), table.table()));
            }
        }
        return made;
    }

    /**
     * What a secondary database holds of its primary, for the statement that refreshes it: nothing writes a
     * secondary database's tables, so each holds the rows its last refresh gave it.
     *
     * @param databaseName the secondary database's stored name
     * @return what it holds, or null where no refresh of this run filled the database that has the name
     */
    HeldReplica held(final String databaseName) {
        final ReplicaIdentities inPlace = identities.get(databaseName);
        final Database standing = engine.getCatalog().findDatabase(databaseName);
        if (inPlace == null || standing == null || inPlace.database != standing) {
            return null;
        }
        final Map<Long, CopiedTable> tables = new HashMap<Long, CopiedTable>();
        for (final Map.Entry<Long, WeakReference<TableStorage>> kept : inPlace.storages.entrySet()) {
            final TableStorage storage = kept.getValue().get();
            if (storage != null) {
                final TableRowsState rows = storage.rowsState();
                tables.put(kept.getKey(), new CopiedTable("", "", rows.rows(), rows.ids(), kept.getKey().longValue(),
                    true));
            }
        }
        // What a refresh brings is owned by the database's owner: a new owner's refresh is applied in any case.
        final boolean sameOwner = Objects.equals(inPlace.owner, standing.getOwner());
        return new HeldReplica(inPlace.sourceRun, sameOwner ? inPlace.sourceState : null, tables);
    }

    /** Ends a refresh that found the primary as the secondary database holds it. */
    void unchanged(final String databaseName, final Database asked) {
        if (engine.getCatalog().findDatabase(databaseName) != asked) {
            throw replaced(databaseName);
        }
        final ReplicaIdentities inPlace = identities.get(databaseName);
        outcomes.put(databaseName, new ReplicaRefreshOutcome(inPlace == null ? 0 : inPlace.storages.size(), 0, 0, 0,
            0, true));
    }

    private static RuntimeException replaced(final String databaseName) {
        return new RuntimeException(SqlCompilationError.of("Database '" + databaseName
            + "' was replaced while it was refreshed."));
    }

    /**
     * Puts built content in a secondary database's place; the calling thread holds the engine alone.
     *
     * @return whether the refresh is done; false where the rows its file leaves out are not in place any more
     */
    private boolean put(final String databaseName, final Database standing, final DatabaseCopy copy,
                        final BuiltReplica built, final RefreshedTables noted, final ReplicaRefreshFiles files,
                        final Path written, final ReplicaIdentities base) {
        final Catalog catalog = engine.getCatalog();
        final Database replica = catalog.findDatabase(databaseName);
        if (replica == null) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Database", databaseName));
        }
        if (replica != standing) {
            // Dropped and made again while the content was built: what was built is not this database's.
            throw replaced(databaseName);
        }
        if (replica.getReplicaOf() == null) {
            throw new RuntimeException(SqlCompilationError.of("Database '" + databaseName
                + "' is not a secondary database."));
        }
        final ReplicaIdentities inPlace = identities.get(databaseName);
        if (inPlace != null && inPlace.database == replica && inPlace.sourceRun.equals(copy.sourceRun())
                && inPlace.sourceSequence > copy.sourceSequence()) {
            // Another session's refresh put a later copy in place while this one was built: the database stays at
            // the later moment, which is no earlier than the moment this refresh asked for.
            if (files != null && written != null) {
                files.discard(written);
            }
            return true;
        }
        if (base != null && !standsAs(base, databaseName, copy)) {
            return false;
        }
        if (files != null && written != null) {
            // The log holds the refresh from here: a restart applies it again, whatever becomes of this run.
            try {
                engine.logReplicaRefresh(replica.getName(), files.publish(written));
            } catch (final IOException unlogged) {
                throw new RuntimeException("The refresh of database '" + databaseName + "' could not be logged: "
                    + unlogged.getMessage(), unlogged);
            }
        }
        RefreshedTables tables = new RefreshedTables(replica, engine.getStorageEngine());
        if (noted != null && noted.foundWhat(tables)) {
            tables = noted;
        } else {
            tables.compare(built, sameRows(databaseName, replica, copy, built));
        }
        tables.findReaders(catalog);
        final Set<String> before = namesIn(replica);
        engine.persistence().swapReplica(replica, built, engine.getStorageEngine());
        tables.goOn(built);
        // What the database held and holds no more is gone, and so is what was granted on it: an object that
        // comes by the name later is another one.
        before.removeAll(namesIn(replica));
        for (final String gone : before) {
            final int at = gone.indexOf('|');
            GrantNames.created(catalog, gone.substring(0, at), gone.substring(at + 1));
        }
        if (engine.getStreamManager() != null) {
            engine.getStreamManager().onDatabaseDropped(replica.getName());
        }
        replica.setReplicaIdentities(built.identities());
        identities.put(replica.getName(), identitiesOf(replica, copy, built));
        if (!engine.replays()) {
            // Its file held every row where the database lacked a refresh before it.
            lacking.remove(replica.getName());
        }
        engine.persistence().noteStatementExecuted();
        return true;
    }

    /** The kind and full name of everything in a database a privilege is granted on by name. */
    private static Set<String> namesIn(final Database database) {
        final Set<String> names = new LinkedHashSet<String>();
        for (final Schema schema : database.storedSchemas()) {
            names.add("SCHEMA|" + QualifiedName.join(database.getName(), schema.getName()));
            for (final Table table : schema.allTables()) {
                names.add("TABLE|" + schema.qualifiedName(table.getName()));
            }
            for (final View view : schema.getViews()) {
                names.add("VIEW|" + schema.qualifiedName(view.getName()));
            }
            for (final DynamicTable table : schema.getDynamicTables()) {
                names.add("DYNAMIC TABLE|" + schema.qualifiedName(table.getName()));
            }
            for (final MaterializedView view : schema.getMaterializedViews()) {
                names.add("MATERIALIZED VIEW|" + schema.qualifiedName(view.getName()));
            }
            for (final Sequence sequence : schema.getSequences()) {
                names.add("SEQUENCE|" + schema.qualifiedName(sequence.getName()));
            }
            for (final Stream stream : schema.getStreams()) {
                names.add("STREAM|" + schema.qualifiedName(stream.getName()));
            }
            for (final Task task : schema.getTasks()) {
                names.add("TASK|" + schema.qualifiedName(task.getName()));
            }
            for (final FileFormat format : schema.allFileFormats()) {
                names.add("FILE FORMAT|" + schema.qualifiedName(format.getName()));
            }
        }
        return names;
    }
}
