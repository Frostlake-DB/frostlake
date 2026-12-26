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
package dev.frostlake.rt.py;

import dev.frostlake.executor.udf.ImportDirectory;
import dev.frostlake.executor.udf.StagedFileReader;

import java.nio.file.Path;
import java.util.List;

/**
 * A routine's imports as its Python code finds them (live-verified): {@code sys._xoptions['snowflake_import_directory']}
 * names the routine's import directory, with a trailing slash, and the {@code .py} and {@code .zip} imports, in the
 * order of the imports, then the directory itself, stand on {@code sys.path} ahead of the site-packages - so
 * {@code import mymod} finds {@code mymod.py} and a package inside an imported zip. The key is there, and the
 * directory empty, for a routine with no imports. See {@link ImportDirectory} for what the directory holds.
 */
final class PythonImports {

    private PythonImports() {
    }

    /**
     * Readies the imports of the routine about to run in the current module.
     *
     * @param routine the routine
     * @param imports the imports it keeps
     */
    static void prepare(final Object routine, final List<String> imports) {
        // Snowpark's SnowflakeFile and session.file read staged files through the engine (see StagedFileReader).
        PythonProcedureExecutor.installSnowparkShim();
        PythonInterpreter.bind("__fl_stage_reader", new StagedFileReader());
        PythonInterpreter.eval("import snowflake.snowpark.files as __fl_files\n"
            + "__fl_files.SnowflakeFile._reader = __fl_stage_reader\n"
            + "del __fl_files\n");
        final ImportDirectory imported = ImportDirectory.prepare(routine, imports);
        final StringBuilder entries = new StringBuilder("[");
        for (final Path module : imported.moduleEntries()) {
            entries.append(literal(module.toString())).append(", ");
        }
        final String directory = imported.directory().toString() + "/";
        entries.append(literal(directory)).append(']');
        PythonInterpreter.eval("import sys as __fl_sys\n"
            + "if not hasattr(__fl_sys, '_xoptions'):\n"
            + "    __fl_sys._xoptions = {}\n"
            + "__fl_sys._xoptions['snowflake_import_directory'] = " + literal(directory) + "\n"
            + "__fl_entries = " + entries + "\n"
            + "for __fl_entry in __fl_entries:\n"
            + "    while __fl_entry in __fl_sys.path:\n"
            + "        __fl_sys.path.remove(__fl_entry)\n"
            + "__fl_at = len(__fl_sys.path)\n"
            + "for __fl_i, __fl_p in enumerate(__fl_sys.path):\n"
            + "    if 'site-packages' in __fl_p:\n"
            + "        __fl_at = __fl_i\n"
            + "        break\n"
            + "__fl_sys.path[__fl_at:__fl_at] = __fl_entries\n"
            + "del __fl_sys, __fl_entries, __fl_entry, __fl_at\n"
            + "try:\n"
            + "    del __fl_i, __fl_p\n"
            + "except NameError:\n"
            + "    pass\n");
    }

    /** A Python string literal of a text. */
    private static String literal(final String text) {
        return "'" + text.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }
}
