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
package dev.frostlake.executor.udf;

import dev.frostlake.config.S3PathResolver;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.StagePathSegments;
import dev.frostlake.metastore.Catalog;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The directory a routine's {@code IMPORTS} are found in at run time, as a Python handler reads them through
 * {@code sys._xoptions['snowflake_import_directory']} (live-verified):
 *
 * <ul>
 *   <li>one directory per routine, the same for every call and row of it, another for another routine; present, and
 *       empty, for a routine with no imports;</li>
 *   <li>a file import lands under its own name, flattened ({@code @st/dir/f.txt} is {@code <dir>/f.txt}); a directory
 *       import ({@code @st/dir/}) lands as a sub-directory of its last name, its files beneath it;</li>
 *   <li>the imports are read again on each call, so a file replaced on its stage after CREATE is seen by the next
 *       call, and a file removed from it fails the call as CREATE would have failed;</li>
 *   <li>a {@code .py} or {@code .zip} import is importable: its path goes on the module path, in the order of the
 *       imports, ahead of the directory itself.</li>
 * </ul>
 *
 * A file is copied again only when its size or modification time differ from the copy, so a large model is not
 * copied for every row. An import on an S3-backed stage is fetched through the engine's {@link S3PathResolver}, as a
 * jar import is.
 */
public final class ImportDirectory {

    /** Each routine's directory, for as long as the routine object lives. */
    private static final Map<Object, Path> DIRECTORIES = Collections.synchronizedMap(new WeakHashMap<Object, Path>());
    /** The catalog and S3 resolver of the call running on this thread, when its caller supplies them. */
    private static final ThreadLocal<Object[]> CONTEXT = new ThreadLocal<Object[]>();
    private static Path root;
    private static long nextId = 1;

    private final Path directory;
    private final List<Path> moduleEntries;

    private ImportDirectory(final Path directory, final List<Path> moduleEntries) {
        this.directory = directory;
        this.moduleEntries = moduleEntries;
    }

    /** @return the directory, its files current */
    public Path directory() {
        return directory;
    }

    /** @return the {@code .py} and {@code .zip} imports' copies, in the order of the imports */
    public List<Path> moduleEntries() {
        return new ArrayList<>(moduleEntries);
    }

    /**
     * The caller of a routine says where its imports' stages are found, for the rest of the call on this thread.
     *
     * @param catalog  the catalog the stages are named in
     * @param resolver the engine's S3 resolver, or null
     * @return what was in force until now, for {@link #exit}
     */
    public static Object[] enter(final Catalog catalog, final S3PathResolver resolver) {
        final Object[] outer = CONTEXT.get();
        CONTEXT.set(new Object[] {catalog, resolver});
        return outer;
    }

    /** @param outer what {@link #enter} answered */
    public static void exit(final Object[] outer) {
        if (outer == null) {
            CONTEXT.remove();
        } else {
            CONTEXT.set(outer);
        }
    }

    /**
     * A routine's import directory, its imports copied in as they are now on their stages.
     *
     * @param routine the routine, which the directory belongs to for as long as it exists
     * @param imports the imports the routine keeps, in written order
     * @return the directory and the imports to put on the module path
     */
    public static ImportDirectory prepare(final Object routine, final List<String> imports) {
        final Path directory = directoryOf(routine);
        // Calls of one routine that run beside each other share its directory.
        synchronized (directory) {
            return filled(directory, imports);
        }
    }

    private static ImportDirectory filled(final Path directory, final List<String> imports) {
        final List<Path> modules = new ArrayList<>();
        if (imports == null || imports.isEmpty()) {
            return new ImportDirectory(directory, modules);
        }
        Catalog catalog = null;
        S3PathResolver resolver = null;
        final Object[] context = CONTEXT.get();
        final ImportLocalizer localizer = JarHandlerLoader.currentLocalizer();
        if (context != null) {
            catalog = (Catalog) context[0];
            resolver = (S3PathResolver) context[1];
        } else if (localizer instanceof QueryExecutor) {
            catalog = ((QueryExecutor) localizer).getCatalog();
            resolver = ((QueryExecutor) localizer).getS3PathResolver();
        }
        for (final String entry : imports) {
            final String written = entry.trim();
            // A file or a directory an internal stage keeps is in the engine's own directory behind the stage.
            final Path kept = localizer != null ? localizer.keptStageFile(written) : null;
            final Path source;
            if (kept != null && written.endsWith("/") && localizer instanceof QueryExecutor) {
                source = ((QueryExecutor) localizer).resolveCopyBaseDir(StagePathSegments.canonicalLocation(written));
            } else if (kept != null) {
                source = kept;
            } else {
                source = new File(JarHandlerLoader.resolveToLocalPath(written, catalog, resolver)).toPath();
            }
            final String relative = relativeOf(written);
            if (written.endsWith("/")) {
                if (source == null || !Files.isDirectory(source)) {
                    throw new ImportedFileMissingException(RoutineImports.missingFile(relative));
                }
                copyTree(source.toFile(), directory.resolve(lastName(written)));
            } else {
                if (!Files.isRegularFile(source)) {
                    throw new ImportedFileMissingException(RoutineImports.missingFile(relative));
                }
                // A staged file by the name it was put under (see StagePathSegments).
                final Path copy = directory.resolve(StagePathSegments.written(StagePathSegments.diskName(source)));
                copyIfChanged(source, copy);
                final String name = copy.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.endsWith(".py") || name.endsWith(".zip")) {
                    modules.add(copy);
                }
            }
        }
        return new ImportDirectory(directory, modules);
    }

    /**
     * The local file a stage location names, {@code @stage/path}, for the call running on this thread: a file an
     * internal stage keeps where the engine keeps it, a file on an S3-backed stage fetched through the engine's S3
     * resolver, a file on a local stage in its directory.
     *
     * @param location the location
     * @return the file's local path, whether or not a file is there
     */
    public static Path localFileOf(final String location) {
        final ImportLocalizer localizer = JarHandlerLoader.currentLocalizer();
        final Path kept = localizer != null ? localizer.keptStageFile(location) : null;
        if (kept != null) {
            return kept;
        }
        final Object[] context = CONTEXT.get();
        Catalog catalog = null;
        S3PathResolver resolver = null;
        if (context != null) {
            catalog = (Catalog) context[0];
            resolver = (S3PathResolver) context[1];
        } else if (localizer instanceof QueryExecutor) {
            catalog = ((QueryExecutor) localizer).getCatalog();
            resolver = ((QueryExecutor) localizer).getS3PathResolver();
        }
        return new File(JarHandlerLoader.resolveToLocalPath(location, catalog, resolver)).toPath();
    }

    /** The path below its stage an import names, as a refusal names it. */
    private static String relativeOf(final String written) {
        final int slash = written.indexOf('/');
        return slash >= 0 ? written.substring(slash + 1) : written;
    }

    /** The last name of a directory import, {@code @st/a/b/} answering {@code b}. */
    private static String lastName(final String written) {
        final String trimmed = written.substring(0, written.length() - 1);
        final int slash = trimmed.lastIndexOf('/');
        return slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
    }

    private static synchronized Path directoryOf(final Object routine) {
        Path directory = DIRECTORIES.get(routine);
        if (directory == null) {
            directory = rootDirectory().resolve(Long.toString(nextId++));
            DIRECTORIES.put(routine, directory);
        }
        try {
            Files.createDirectories(directory);
        } catch (final IOException failed) {
            throw new RuntimeException("Cannot create the import directory " + directory + ": " + failed.getMessage(),
                failed);
        }
        return directory;
    }

    private static Path rootDirectory() {
        if (root == null) {
            try {
                root = Files.createTempDirectory("frostlake-imports");
            } catch (final IOException failed) {
                throw new RuntimeException("Cannot create the import root: " + failed.getMessage(), failed);
            }
            final Path made = root;
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    delete(made.toFile());
                }
            }, "frostlake-imports-cleanup"));
        }
        return root;
    }

    private static void copyTree(final File source, final Path target) {
        final File[] entries = source.listFiles();
        if (entries == null) {
            return;
        }
        for (final File entry : entries) {
            if (StagePathSegments.OWN_FILE.equals(entry.getName())) {
                // A file a stage keeps under a directory's own name has no place beside that directory's files.
                continue;
            }
            final Path copy = target.resolve(StagePathSegments.written(entry.getName()));
            if (entry.isDirectory()) {
                copyTree(entry, copy);
            } else if (entry.isFile()) {
                copyIfChanged(entry.toPath(), copy);
            }
        }
    }

    private static void copyIfChanged(final Path source, final Path copy) {
        try {
            final FileTime modified = Files.getLastModifiedTime(source);
            if (Files.isRegularFile(copy) && Files.size(copy) == Files.size(source)
                    && Files.getLastModifiedTime(copy).equals(modified)) {
                return;
            }
            Files.createDirectories(copy.getParent());
            // Moved into place whole: a call of the routine that still runs may be reading the file it replaces.
            final Path arriving = Files.createTempFile(copy.getParent(), ".arriving", null);
            Files.copy(source, arriving, StandardCopyOption.REPLACE_EXISTING);
            Files.setLastModifiedTime(arriving, modified);
            Files.move(arriving, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (final IOException failed) {
            throw new RuntimeException("Cannot copy the import " + source + ": " + failed.getMessage(), failed);
        }
    }

    private static void delete(final File file) {
        final File[] entries = file.listFiles();
        if (entries != null) {
            for (final File entry : entries) {
                delete(entry);
            }
        }
        if (!file.delete()) {
            file.deleteOnExit();
        }
    }
}
