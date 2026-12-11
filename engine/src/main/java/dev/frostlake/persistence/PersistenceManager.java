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

import dev.frostlake.config.EngineConfig;
import dev.frostlake.config.S3PathResolver;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.StatementSession;
import dev.frostlake.security.StoredSecretCipher;
import dev.frostlake.storage.StorageEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
        scheduler.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                // Skip the interval entirely while no statement has run since the last save — an
                // idle engine otherwise rewrote the whole catalog every interval. The flag is
                // cleared BEFORE the write, so a statement landing mid-save re-dirties for the
                // next interval instead of being lost.
                if (!running || !dirtySinceAutoSave.getAndSet(false)) {
                    return;
                }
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
            }
        }, interval, interval, TimeUnit.SECONDS);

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
