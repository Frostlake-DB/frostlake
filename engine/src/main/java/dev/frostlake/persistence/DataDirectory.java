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

import dev.frostlake.BuildInfo;
import dev.frostlake.config.EngineConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/**
 * The one directory an engine keeps its data in, what {@code data.directory}, a server's {@code --data <dir>} and
 * {@code jdbc:frostlake:file:<dir>} name alike: the write-ahead log {@code wal.log} with its checkpoints and the files
 * its records name, the internal stages, and {@code frostlake.lock}, which keeps a second process out. What such a
 * directory configures is decided here for all of them, so a directory one of them wrote opens with the others.
 */
public final class DataDirectory {

    private static final Logger logger = LoggerFactory.getLogger(DataDirectory.class);

    /** The environment variable that moves the persisted-data directory of an engine told nothing else. */
    private static final String ENVIRONMENT = "SQL_ENGINE_DATA_DIR";
    private static final String LOG = "wal.log";
    private static final String CHECKPOINTS = "wal-checkpoints";
    /** Says which layout the directory has, and the version that opened it last. */
    static final String LAYOUT_FILE = "frostlake-data.properties";
    /** The layout this engine writes and the newest it reads. */
    static final int LAYOUT = 1;

    private final Path directory;
    private final DataDirectoryLock lock;
    private boolean closed;

    private DataDirectory(final Path directory, final DataDirectoryLock lock) {
        this.directory = directory;
        this.lock = lock;
    }

    /**
     * Everything a data directory configures.
     *
     * @param dir           the directory
     * @param snapshotsOnly whether it is kept by snapshots alone, as {@code ?wal=false} asks of the JDBC URL
     * @return the settings, to be laid over a configuration
     * @throws IOException when the directory's path cannot be resolved
     */
    public static Properties settings(final String dir, final boolean snapshotsOnly) throws IOException {
        final String canonical = new File(dir).getCanonicalPath();
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_DATA_DIRECTORY, canonical);
        settings.setProperty(EngineConfig.PROP_DATA_DIRECTORY_SNAPSHOTS_ONLY, String.valueOf(snapshotsOnly));
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, canonical);
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, canonical + File.separator + LOG);
        // The log is the restore path where there is one: snapshot persistence beside it would only be ignored.
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, String.valueOf(snapshotsOnly));
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, String.valueOf(!snapshotsOnly));
        settings.setProperty(EngineConfig.PROP_DURABILITY_CHECKPOINT_INTERVAL, EngineConfig.CHECKPOINT_AUTO);
        return settings;
    }

    /**
     * Lays what the configuration's data directory configures over the configuration, where it names one. A checkpoint
     * interval the configuration sets is kept.
     *
     * @param config the configuration an engine starts with
     * @throws DataDirectoryException when another of its settings contradicts the directory
     */
    public static void configure(final EngineConfig config) {
        final String dir = config.getDataDirectory();
        if (dir == null) {
            return;
        }
        final boolean snapshotsOnly = config.getBooleanProperty(EngineConfig.PROP_DATA_DIRECTORY_SNAPSHOTS_ONLY,
            false);
        if (!snapshotsOnly) {
            requireNoContradiction(config, EngineConfig.PROP_DATA_DIRECTORY + "=" + dir, dir);
        }
        final Properties settings = resolved(dir, snapshotsOnly);
        for (final String key : settings.stringPropertyNames()) {
            if (!EngineConfig.PROP_DURABILITY_CHECKPOINT_INTERVAL.equals(key) || !config.isSet(key)) {
                config.setProperty(key, settings.getProperty(key));
            }
        }
    }

    private static Properties resolved(final String dir, final boolean snapshotsOnly) {
        try {
            return settings(dir, snapshotsOnly);
        } catch (final IOException unresolved) {
            throw new DataDirectoryException("The data directory " + dir + " cannot be used: "
                + unresolved.getMessage(), unresolved);
        }
    }

    /**
     * Refuses a configuration that names a data directory and something that cannot hold beside it.
     *
     * @param config the configuration
     * @param named  the setting that names the directory, as its user wrote it
     * @param dir    the directory
     * @throws DataDirectoryException naming both settings
     */
    public static void requireNoContradiction(final EngineConfig config, final String named, final String dir) {
        requireNoContradiction(config, named, dir, System.getenv(ENVIRONMENT));
    }

    /** {@link #requireNoContradiction(EngineConfig, String, String)} with the environment variable's value given. */
    static void requireNoContradiction(final EngineConfig config, final String named, final String dir,
                                       final String environment) {
        final Properties settings = resolved(dir, false);
        final String canonical = settings.getProperty(EngineConfig.PROP_DATA_DIRECTORY);
        if (config.isSet(EngineConfig.PROP_PERSISTENCE_ENABLED) && config.isPersistenceEnabled()) {
            throw contradiction(named, EngineConfig.PROP_PERSISTENCE_ENABLED + "=true",
                "a data directory is kept by a write-ahead log, not by periodic snapshots");
        }
        if (config.isSet(EngineConfig.PROP_DURABILITY_WAL_ENABLED) && !config.isWalEnabled()) {
            throw contradiction(named, EngineConfig.PROP_DURABILITY_WAL_ENABLED + "=false",
                "a data directory is kept by a write-ahead log");
        }
        if (config.isSet(EngineConfig.PROP_PERSISTENCE_DIRECTORY)) {
            if (!canonical.equals(canonicalOf(config.getPersistenceDirectory()))) {
                throw contradiction(named, EngineConfig.PROP_PERSISTENCE_DIRECTORY + "="
                    + config.getPersistenceDirectory(), "they name different directories");
            }
        } else if (environment != null && !environment.trim().isEmpty()
                && !canonical.equals(canonicalOf(environment.trim()))) {
            throw contradiction(named, "the environment variable " + ENVIRONMENT + "=" + environment.trim(),
                "they name different directories");
        }
        if (config.isSet(EngineConfig.PROP_DURABILITY_WAL_FILE)
                && !settings.getProperty(EngineConfig.PROP_DURABILITY_WAL_FILE)
                    .equals(canonicalOf(config.getWalFile()))) {
            throw contradiction(named, EngineConfig.PROP_DURABILITY_WAL_FILE + "=" + config.getWalFile(),
                "a data directory keeps its log in the directory, as " + LOG);
        }
    }

    private static DataDirectoryException contradiction(final String named, final String other, final String why) {
        return new DataDirectoryException(named + " and " + other + " contradict each other: " + why
            + ". Remove one of them.");
    }

    private static String canonicalOf(final String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (final IOException unresolved) {
            return path;
        }
    }

    /**
     * Refuses, for a server, a directory that holds files and none of an engine's: a mistyped path must not fill a
     * directory of something else.
     *
     * @param config the configuration a server starts with
     * @throws DataDirectoryException when the directory holds something else
     */
    public static void requireOwn(final EngineConfig config) {
        final String dir = config.getDataDirectory();
        if (dir == null) {
            return;
        }
        final Path directory = Path.of(canonicalOf(dir));
        if (!Files.isDirectory(directory) || Files.exists(directory.resolve(LOG))) {
            return;
        }
        requireReadable(directory);
        try {
            requireNoOtherSave(directory);
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
                for (final Path entry : entries) {
                    final String name = entry.getFileName().toString();
                    if (!mayStandInNew(name)) {
                        throw new DataDirectoryException("The directory " + directory + " holds " + name
                            + " and no Frostlake data: nothing was written into it. Name an empty directory, one that"
                            + " does not exist yet, or one a Frostlake engine wrote.");
                    }
                }
            }
        } catch (final IOException unreadable) {
            throw cannotRead(directory, unreadable);
        }
    }

    /**
     * Whether a directory with no log yet may hold a file of a name: what an engine that ended at its very start left,
     * what a file system or a repository keeps in an otherwise empty directory, and what a server started inside the
     * directory brings.
     */
    private static boolean mayStandInNew(final String name) {
        return "stages".equals(name) || DataDirectoryLock.LOCK_FILE_NAME.equals(name) || LAYOUT_FILE.equals(name)
            || CHECKPOINTS.equals(name) || "lost+found".equals(name) || ".gitkeep".equals(name)
            || ".gitignore".equals(name) || ".DS_Store".equals(name) || "frostlake.properties".equals(name)
            || name.startsWith("db-engine.log");
    }

    /**
     * Takes the directory a configuration names for one engine: makes it where it is missing, refuses one this engine
     * cannot read, and locks it.
     *
     * @param config the configuration, as {@link #configure} left it
     * @return the directory, held until {@link #close}, or null where the configuration names none
     * @throws DataDirectoryException when the directory cannot be used, with nothing written into it
     */
    public static DataDirectory open(final EngineConfig config) {
        if (config.getDataDirectory() == null) {
            return null;
        }
        final Path directory = Path.of(config.getDataDirectory());
        if (Files.exists(directory) && !Files.isDirectory(directory)) {
            throw new DataDirectoryException("The data directory " + directory + " is a file, not a directory.");
        }
        try {
            Files.createDirectories(directory);
        } catch (final IOException notMade) {
            throw new DataDirectoryException("The data directory " + directory + " does not exist and cannot be created: "
                + reason(notMade), notMade);
        }
        requireReadable(directory);
        try {
            requireKnownLayout(directory);
            if (config.isWalEnabled()) {
                requireLog(directory);
            }
        } catch (final IOException unreadable) {
            throw cannotRead(directory, unreadable);
        }
        final DataDirectory taken;
        try {
            taken = new DataDirectory(directory, DataDirectoryLock.acquire(directory));
        } catch (final FileSystemException | FileNotFoundException notLocked) {
            throw cannotRead(directory, notLocked);
        } catch (final IOException held) {
            throw new DataDirectoryException(held.getMessage(), held);
        }
        if (config.isWalEnabled() && !Files.exists(directory.resolve(LOG))) {
            // A first start: whatever else stands in the directory, no former version kept stages elsewhere for it.
            try {
                Files.createDirectories(directory.resolve("stages"));
            } catch (final IOException notMade) {
                taken.close();
                throw cannotRead(directory, notMade);
            }
        }
        return taken;
    }

    /**
     * Takes the lock of the directory an engine keeps its write-ahead log in where its configuration names no data
     * directory, so that no second process writes the same log. Nothing else about the directory is judged. A file
     * system that knows no locks leaves it unguarded, as it was.
     *
     * @param config the configuration, as {@link #configure} left it
     * @return the lock's holder, let go by {@link #close}, or null where there is nothing to guard
     * @throws DataDirectoryException when another process has the directory
     */
    public static DataDirectory guardLog(final EngineConfig config) {
        if (config.getDataDirectory() != null || !config.isWalEnabled()) {
            return null;
        }
        final Path directory = Path.of(config.getWalFile()).toAbsolutePath().getParent();
        try {
            Files.createDirectories(directory);
            return new DataDirectory(directory, DataDirectoryLock.share(directory));
        } catch (final DirectoryInUseException held) {
            throw new DataDirectoryException(held.getMessage(), held);
        } catch (final IOException notLocked) {
            // The log's own opening says what is wrong with the directory, if anything is.
            logger.warn("The write-ahead log's directory {} is not locked against a second process: {}", directory,
                notLocked.getMessage());
            return null;
        }
    }

    private static void requireReadable(final Path directory) {
        if (!Files.isReadable(directory) || !Files.isWritable(directory) || !Files.isExecutable(directory)) {
            throw new DataDirectoryException("The data directory " + directory + " cannot be read and written by the user "
                + System.getProperty("user.name") + ", whom the engine runs as.");
        }
    }

    private static DataDirectoryException cannotRead(final Path directory, final IOException unreadable) {
        return new DataDirectoryException("The data directory " + directory + " cannot be read: " + reason(unreadable),
            unreadable);
    }

    /** What an I/O failure says, with its kind: many of them say no more than the path. */
    private static String reason(final IOException failure) {
        return failure.getClass().getSimpleName() + ": " + failure.getMessage();
    }

    /** Refuses a directory whose layout a later version of the engine changed. */
    private static void requireKnownLayout(final Path directory) throws IOException {
        final Path file = directory.resolve(LAYOUT_FILE);
        if (!Files.isRegularFile(file)) {
            return;
        }
        final Properties written = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            written.load(in);
        }
        final int layout;
        try {
            layout = Integer.parseInt(written.getProperty("layout", "").trim());
        } catch (final NumberFormatException none) {
            throw new DataDirectoryException("The data directory " + directory + " does not say which layout it has: its "
                + LAYOUT_FILE + " holds no layout number. Nothing was changed.");
        }
        if (layout > LAYOUT) {
            throw later(directory, "has layout " + layout + ", written by Frostlake "
                + written.getProperty("version", "of an unknown version"), "layout " + LAYOUT);
        }
    }

    private static DataDirectoryException later(final Path directory, final String holds, final String reads) {
        return new DataDirectoryException("The data directory " + directory + " " + holds + "; this is Frostlake "
            + BuildInfo.version() + ", which reads up to " + reads
            + ". Start it with the version that wrote it or a later one. Nothing was changed.");
    }

    /** Refuses a directory whose log this engine cannot read, or that keeps its data some other way. */
    private static void requireLog(final Path directory) throws IOException {
        final Path log = directory.resolve(LOG);
        final int version = WriteAheadLog.versionIn(log);
        if (version < 0) {
            throw new DataDirectoryException("The directory " + directory + " is no Frostlake data directory: its " + LOG
                + " is not a write-ahead log of Frostlake. Nothing was changed.");
        }
        if (version > WriteAheadLog.newestVersion()) {
            throw later(directory, "has a write-ahead log of version " + version + ", written by Frostlake "
                + WriteAheadLog.writerIn(log), "version "
                + WriteAheadLog.newestVersion());
        }
        if (!Files.exists(log)) {
            requireNoOtherSave(directory);
        } else if (holdsSnapshots(directory)) {
            logger.warn("The data directory {} also holds a save of snapshot persistence, which is not read: the"
                + " write-ahead log is", directory);
        }
    }

    /** Refuses a directory without a log that holds data all the same, which an engine would start empty beside. */
    private static void requireNoOtherSave(final Path directory) throws IOException {
        if (holdsSnapshots(directory)) {
            throw new DataDirectoryException("The data directory " + directory + " was written by snapshot persistence"
                + " and has no write-ahead log, so an engine that keeps one would start without its data. Open it with "
                + EngineConfig.PROP_PERSISTENCE_ENABLED + "=true and " + EngineConfig.PROP_PERSISTENCE_DIRECTORY + "="
                + directory + ", or as jdbc:frostlake:file:" + directory + "?wal=false, or name another directory."
                + " Nothing was changed.");
        }
        final Path checkpoints = directory.resolve(CHECKPOINTS);
        if (!Files.isDirectory(checkpoints)) {
            return;
        }
        try (DirectoryStream<Path> kept = Files.newDirectoryStream(checkpoints, "cp-*")) {
            for (final Path checkpoint : kept) {
                if (CheckpointFiles.isWhole(checkpoint)) {
                    throw new DataDirectoryException("The data directory " + directory + " holds the checkpoint "
                        + checkpoint.getFileName() + " and no " + LOG + ", which says what to restore: the directory was"
                        + " copied or restored in part. Bring its " + LOG + " back, or name another directory. Nothing"
                        + " was changed.");
                }
            }
        }
    }

    private static boolean holdsSnapshots(final Path directory) {
        return Files.exists(directory.resolve("CURRENT")) || Files.exists(directory.resolve("catalog.dat"));
    }

    /**
     * Says in the directory which layout it has and which version runs on it, once the engine has started. The stages'
     * directory exists by then, so an engine of a version before this file does not take it for a former run's data.
     */
    public void started() {
        final Path file = directory.resolve(LAYOUT_FILE);
        try {
            final String text = "# Frostlake data directory\nlayout=" + LAYOUT + "\nversion=" + BuildInfo.version() + "\n";
            if (Files.exists(file) && text.equals(Files.readString(file))) {
                return;
            }
            final Path written = directory.resolve(LAYOUT_FILE + ".tmp");
            try (OutputStream out = Files.newOutputStream(written)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            DurableFiles.syncFile(written);
            Files.move(written, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            DurableFiles.syncDirectory(directory);
        } catch (final IOException notWritten) {
            // The data does not depend on it: a directory without the file has the first layout.
            logger.warn("Could not write {}", file, notWritten);
        }
    }

    /**
     * The directory's path.
     *
     * @return the path
     */
    public Path path() {
        return directory;
    }

    /** Lets the directory go; another engine may take it. A second call does nothing. */
    public synchronized void close() {
        if (!closed) {
            closed = true;
            lock.release();
        }
    }
}
