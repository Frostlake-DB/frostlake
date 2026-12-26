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

import dev.frostlake.PeriodicJob;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.config.S3PathResolver;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.StatementSession;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.security.StoredSecretCipher;
import dev.frostlake.storage.StorageEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages persistence of catalog metadata and table data to disk
 */
public class PersistenceManager {

    private static final Logger logger = LoggerFactory.getLogger(PersistenceManager.class);
    /** The name of the thread the autosaves run on. */
    public static final String AUTOSAVE_THREAD = "frostlake-autosave";

    private final EngineConfig config;
    /** What secrets are written to disk under; null where the configuration names no key. */
    private final StoredSecretCipher cipher;
    private final Path dataDirectory;
    /** The saves of the data directory, each whole in a directory of its own. */
    private final SnapshotGenerations generations;
    private final ScheduledExecutorService scheduler;
    private volatile boolean running;
    /** True when a statement has run since the last autosave; starts true so the first interval writes. */
    private final AtomicBoolean dirtySinceAutoSave = new AtomicBoolean(true);

    /**
     * Note that a statement ran (or was attempted — a failed one can still leave a persistent
     * change, e.g. an advanced sequence), so the next autosave interval must write.
     */
    public void noteStatementExecuted() {
        dirtySinceAutoSave.set(true);
    }

    public PersistenceManager(final EngineConfig config) {
        this.config = config;
        this.cipher = StoredSecretCipher.of(config);
        this.dataDirectory = Paths.get(config.getPersistenceDirectory());
        this.generations = new SnapshotGenerations(dataDirectory);
        // A daemon: an engine that is never shut down must not keep the JVM alive.
        this.scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable runnable) {
                final Thread thread = new Thread(runnable, AUTOSAVE_THREAD);
                thread.setDaemon(true);
                return thread;
            }
        });
        this.running = false;
    }

    /**
     * Initialize persistence directory structure
     */
    public void initialize() throws IOException {
        if (!config.isPersistenceEnabled()) {
            logger.info("Persistence is disabled");
            return;
        }

        Files.createDirectories(dataDirectory);
        logger.info("Persistence initialized at: {}", dataDirectory.toAbsolutePath());
    }

    /**
     * Start auto-save scheduler if enabled. Each save runs through the guard, which holds the engine while the
     * snapshot is written.
     */
    public void startAutoSave(final Catalog catalog, final StorageEngine storageEngine, final AutoSaveGuard guard) {
        if (!config.isPersistenceEnabled() || !config.isAutoSaveEnabled()) {
            return;
        }

        running = true;
        final int interval = config.getSaveIntervalSeconds();
        scheduler.scheduleAtFixedRate(new PeriodicJob("The auto-save", new Runnable() {
            @Override
            public void run() {
                // Skip the interval entirely while no statement has run since the last save — an
                // idle engine otherwise rewrote the whole catalog every interval. The flag is
                // cleared BEFORE the write, so a statement landing mid-save re-dirties for the
                // next interval instead of being lost.
                if (!running || !dirtySinceAutoSave.getAndSet(false)) {
                    return;
                }
                // A save that does not come to its end, whatever ended it, is owed to the next interval.
                boolean over = false;
                try {
                    guard.runAlone(new Runnable() {
                        @Override
                        public void run() {
                            if (!running) {
                                return;
                            }
                            try {
                                saveCatalog(catalog, storageEngine);
                                logger.debug("Auto-save completed");
                            } catch (final Exception e) {
                                dirtySinceAutoSave.set(true);
                                logger.error("Auto-save failed", e);
                            }
                        }
                    });
                    over = true;
                } finally {
                    if (!over) {
                        dirtySinceAutoSave.set(true);
                    }
                }
            }
        }), interval, interval, TimeUnit.SECONDS);

        logger.info("Auto-save enabled with interval: {} seconds", interval);
    }

    /**
     * Stop auto-save scheduler
     */
    public void stopAutoSave() {
        running = false;
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (final InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Write a full state snapshot (catalog + table data) into {@code dir}, regardless of the
     * {@code persistence.enabled} flag — the durable side of a WAL checkpoint. The WAL records this
     * snapshot's reference only after this returns, so a crash here just leaves an ignored orphan directory.
     */
    public void checkpointTo(final Path dir, final Catalog catalog, final StorageEngine storageEngine)
            throws IOException {
        final Path tablesDir = dir.resolve("tables");
        Files.createDirectories(tablesDir);
        // Written as no session's: a statement of one session may be what writes it as it ends, and a schema
        // lists to a session only its own temporary objects, where the snapshot holds every session's.
        final Long session = StatementSession.current();
        StatementSession.unbind();
        try {
            CatalogSnapshotWriter.writeCatalogTo(dir.resolve("catalog.dat"), tablesDir, catalog, storageEngine,
                cipher);
        } finally {
            StatementSession.bind(session);
        }
        // The snapshot's own directory is a new name in its parent, durable once the parent is.
        DurableFiles.syncDirectory(dir.toAbsolutePath().getParent());
    }

    /**
     * The checkpoints of a write-ahead log.
     *
     * @param directory where they lie
     * @return what writes and reads them
     */
    public CheckpointStore checkpoints(final Path directory) {
        return new CheckpointStore(directory, cipher, new S3PathResolver(config));
    }

    /**
     * Writes a write-ahead log's checkpoint: the rows that are new since the last one, and where all of them lie (see
     * {@link CheckpointStore#write}). The log names it only after this returns.
     *
     * @param checkpoints   the log's checkpoints
     * @param ref           the checkpoint's name
     * @param sequence      its number
     * @param catalog       the catalog
     * @param storageEngine the tables' rows
     * @throws IOException when it cannot be written
     */
    public void writeCheckpoint(final CheckpointStore checkpoints, final String ref, final long sequence,
                                final Catalog catalog, final StorageEngine storageEngine) throws IOException {
        // Written as no session's, as checkpointTo's is.
        final Long session = StatementSession.current();
        StatementSession.unbind();
        try {
            checkpoints.write(ref, sequence, catalog, storageEngine);
        } finally {
            StatementSession.bind(session);
        }
    }

    /**
     * Restores a write-ahead log's checkpoint, in this version's form or a former one's.
     *
     * @param checkpoints   the log's checkpoints
     * @param dir           the checkpoint's directory
     * @param sequence      its number
     * @param catalog       the catalog
     * @param storageEngine takes the rows
     * @throws IOException            when it cannot be read
     * @throws ClassNotFoundException when it holds what this version does not know
     */
    public void restoreCheckpoint(final CheckpointStore checkpoints, final Path dir, final long sequence,
                                  final Catalog catalog, final StorageEngine storageEngine)
            throws IOException, ClassNotFoundException {
        if (CheckpointFiles.isFormer(dir)) {
            restoreFrom(dir, catalog, storageEngine);
        } else {
            checkpoints.restore(dir.getFileName().toString(), sequence, catalog, storageEngine);
        }
    }

    /**
     * Build the full engine state entirely in memory — the write half of an in-JVM engine clone.
     * The catalog snapshot is returned; every table's rows land in {@code tableData}.
     */
    public CatalogSnapshot buildState(final Catalog catalog, final StorageEngine storageEngine,
                                      final MemoryTableDataStore tableData) throws IOException {
        return CatalogSnapshotWriter.buildSnapshot(catalog, storageEngine, tableData);
    }

    /** Apply an in-memory engine state (from {@link #buildState}) into a fresh catalog + storage. */
    public void applyState(final CatalogSnapshot snapshot, final MemoryTableDataStore tableData,
                           final Catalog catalog, final StorageEngine storageEngine)
            throws IOException, ClassNotFoundException {
        CatalogSnapshotReader.applySnapshot(snapshot, tableData, new S3PathResolver(config), catalog, storageEngine);
    }

    /**
     * Takes what a copy of one database is made of, while the caller holds the engine still (see
     * {@link DatabaseCopyTaker#look}): references, in time that does not grow with the tables' rows.
     *
     * @param catalog       the catalog
     * @param storageEngine the storage
     * @param databaseName  the database's stored name
     * @return what was taken, for {@link #copyOf}
     */
    public DatabaseCopyLook lookAtDatabase(final Catalog catalog, final StorageEngine storageEngine,
                                           final String databaseName) {
        return DatabaseCopyTaker.look(catalog, storageEngine, databaseName);
    }

    /**
     * Makes the copy of a database from what {@link #lookAtDatabase} took, holding nothing of the engine.
     *
     * @param look what was taken
     * @param run  what tells this run of the engine from another
     * @return the copy
     * @throws DanglingReferencesException when something in the database refers to what the copy cannot hold
     */
    public DatabaseCopy copyOf(final DatabaseCopyLook look, final String run) {
        return DatabaseCopyTaker.finish(look, config.getOrganizationName(), config.getAccountName(), run);
    }

    /**
     * Builds a secondary database's content from a copy of its primary, beside the database that stands (see
     * {@link DatabaseCopyApplier#build}); the caller need hold nothing of the engine.
     *
     * @param copy          the copy
     * @param replicaName   the secondary database's stored name
     * @param catalog       the catalog
     * @param storageEngine the storage
     * @param remembered    the identities the secondary's objects took at earlier refreshes, by the primary's
     * @param owner         the role that owns the secondary database, and what a refresh brings into it
     * @return the content, for {@link #swapReplica}
     */
    public BuiltReplica buildReplica(final DatabaseCopy copy, final String replicaName, final Catalog catalog,
                                     final StorageEngine storageEngine, final Map<String, String> remembered,
                                     final String owner) {
        try {
            return DatabaseCopyApplier.build(copy, replicaName, catalog, storageEngine, new S3PathResolver(config),
                remembered, owner);
        } catch (final IOException | ClassNotFoundException unreadable) {
            throw new IllegalStateException("The copy of database " + copy.sourceDatabase() + " cannot be applied: "
                + unreadable.getMessage(), unreadable);
        }
    }

    /**
     * Replaces a secondary database's content by a built one, while the caller holds the engine alone (see
     * {@link DatabaseCopyApplier#swap}).
     *
     * @param replica       the secondary database
     * @param built         the content
     * @param storageEngine the storage
     */
    public void swapReplica(final Database replica, final BuiltReplica built, final StorageEngine storageEngine) {
        DatabaseCopyApplier.swap(replica, built, storageEngine);
    }

    /**
     * Restore a full state snapshot previously written by {@link #checkpointTo} into the live catalog +
     * storage, regardless of the {@code persistence.enabled} flag — used during WAL recovery.
     */
    public void restoreFrom(final Path dir, final Catalog catalog, final StorageEngine storageEngine)
            throws IOException, ClassNotFoundException {
        CatalogSnapshotReader.readCatalogFrom(dir.resolve("catalog.dat"), dir.resolve("tables"),
            new S3PathResolver(config), catalog, storageEngine, cipher);
    }

    /**
     * Saves the catalog and every table's rows into a new generation of the data directory, which becomes the
     * current save only once all of it is on the disk: a save that fails or is interrupted leaves the save before
     * it whole (see {@link SnapshotGenerations}).
     */
    public void saveCatalog(final Catalog catalog, final StorageEngine storageEngine) throws IOException {
        if (!config.isPersistenceEnabled()) {
            return;
        }
        final Path generation = generations.begin();
        // Written as no session's, as a checkpoint's snapshot is (see checkpointTo).
        final Long session = StatementSession.current();
        StatementSession.unbind();
        try {
            CatalogSnapshotWriter.writeCatalogTo(SnapshotGenerations.catalogOf(generation),
                SnapshotGenerations.tablesOf(generation), catalog, storageEngine, cipher);
        } finally {
            StatementSession.bind(session);
        }
        generations.commit(generation);
    }

    /**
     * Load catalog metadata from disk
     */
    public void loadCatalog(final Catalog catalog, final StorageEngine storageEngine) throws IOException, ClassNotFoundException {
        if (!config.isPersistenceEnabled()) {
            return;
        }
        final Path save = generations.current();
        CatalogSnapshotReader.readCatalogFrom(SnapshotGenerations.catalogOf(save), SnapshotGenerations.tablesOf(save),
            new S3PathResolver(config), catalog, storageEngine, cipher);
    }

    /**
     * Clear all persisted data
     */
    public void clearAll() throws IOException {
        if (!config.isPersistenceEnabled()) {
            return;
        }

        generations.clear();
        logger.info("All persisted data cleared");
    }
}
