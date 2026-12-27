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
package dev.frostlake.udf;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A Python routine's IMPORTS at run time (live-verified): {@code sys._xoptions['snowflake_import_directory']} names
 * one directory per routine, with a trailing slash, the same for every call; file imports land in it flattened, a
 * directory import as a sub-directory; a {@code .py} or {@code .zip} import is importable, ahead of the directory on
 * {@code sys.path}; a file replaced on its stage is seen by the next call, and a file removed fails the call.
 */
public class PythonImportsAtRunTimeTest extends MeasuredCellsTestSupport {

    private static final String RUNTIME = " LANGUAGE PYTHON RUNTIME_VERSION = '3.11' ";

    @BeforeEach
    public void stage() {
        enableLocalStageUrls(engine);
        engine.execute("CREATE OR REPLACE STAGE st");
        stageLocalFile("st", "a.txt", "hello-top");
        stageLocalFile("st/dir", "f.txt", "hello-dir");
        stageLocalFile("st", "mymod.py", "def inc(x):\n    return x + 1\n");
        stageLocalBytes("st", "pz.zip", zip());
    }

    private static byte[] zip() {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry("zmod.py"));
            out.write("V = 10\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("zpkg/__init__.py"));
            out.write("W = 100\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        } catch (final IOException failed) {
            throw new RuntimeException(failed);
        }
        return bytes.toByteArray();
    }

    @Test
    public void aFileImportIsReadFromTheDirectoryFlattened() {
        engine.execute("CREATE OR REPLACE FUNCTION rd() RETURNS VARCHAR" + RUNTIME
            + "IMPORTS = ('@st/a.txt', '@st/dir/f.txt') HANDLER = 'h' AS $$\n"
            + "import os, sys\n"
            + "d = sys._xoptions['snowflake_import_directory']\n"
            + "top = open(os.path.join(d, 'a.txt')).read()\n"
            + "def h():\n"
            + "    return d[-1] + '|' + top + '|' + open(os.path.join(d, 'f.txt')).read()\n$$");
        assertAnswer("/|hello-top|hello-dir", "SELECT rd()");
    }

    @Test
    public void aDirectoryImportKeepsItsName() {
        engine.execute("CREATE OR REPLACE FUNCTION rdir() RETURNS VARCHAR" + RUNTIME
            + "IMPORTS = ('@st/dir/') HANDLER = 'h' AS $$\n"
            + "import os, sys\n"
            + "def h():\n"
            + "    return open(os.path.join(sys._xoptions['snowflake_import_directory'], 'dir', 'f.txt')).read()\n$$");
        assertAnswer("hello-dir", "SELECT rdir()");
    }

    @Test
    public void pyAndZipImportsAreImportableAheadOfTheDirectory() {
        engine.execute("CREATE OR REPLACE FUNCTION mods() RETURNS VARCHAR" + RUNTIME
            + "IMPORTS = ('@st/mymod.py', '@st/pz.zip') HANDLER = 'h' AS $$\n"
            + "import sys, mymod, zmod, zpkg\n"
            + "def h():\n"
            + "    d = sys._xoptions['snowflake_import_directory']\n"
            + "    p = sys.path\n"
            + "    order = p.index(d + 'mymod.py') < p.index(d + 'pz.zip') < p.index(d)\n"
            + "    return str(mymod.inc(1) + zmod.V + zpkg.W) + '|' + str(order)\n$$");
        assertAnswer("112|True", "SELECT mods()");
    }

    @Test
    public void aRoutineWithoutImportsHasAnEmptyDirectory() {
        engine.execute("CREATE OR REPLACE FUNCTION none_imp() RETURNS VARCHAR" + RUNTIME
            + "HANDLER = 'h' AS $$\n"
            + "import os, sys\n"
            + "def h():\n"
            + "    d = sys._xoptions['snowflake_import_directory']\n"
            + "    return str(os.path.isdir(d)) + '|' + str(len(os.listdir(d)))\n$$");
        assertAnswer("True|0", "SELECT none_imp()");
    }

    @Test
    public void everyRowOfOneRoutineSeesOneDirectory() {
        engine.execute("CREATE OR REPLACE FUNCTION dir_of(x INT) RETURNS VARCHAR" + RUNTIME
            + "IMPORTS = ('@st/a.txt') HANDLER = 'h' AS $$\n"
            + "import sys\n"
            + "def h(x):\n"
            + "    return sys._xoptions['snowflake_import_directory']\n$$");
        engine.execute("CREATE OR REPLACE FUNCTION dir_of_other(x INT) RETURNS VARCHAR" + RUNTIME
            + "HANDLER = 'h' AS $$\n"
            + "import sys\n"
            + "def h(x):\n"
            + "    return sys._xoptions['snowflake_import_directory']\n$$");
        assertAnswer("1", "SELECT COUNT(DISTINCT dir_of(seq4())) FROM TABLE(GENERATOR(ROWCOUNT => 50))");
        assertAnswer("false", "SELECT dir_of(1) = dir_of_other(1)");
    }

    @Test
    public void aReplacedFileIsSeenAndARemovedOneFailsTheCall() throws IOException {
        stageLocalFile("st", "gone.txt", "first");
        engine.execute("CREATE OR REPLACE FUNCTION rf() RETURNS VARCHAR" + RUNTIME
            + "IMPORTS = ('@st/gone.txt') HANDLER = 'h' AS $$\n"
            + "import os, sys\n"
            + "def h():\n"
            + "    return open(os.path.join(sys._xoptions['snowflake_import_directory'], 'gone.txt')).read()\n$$");
        assertAnswer("first", "SELECT rf()");
        final Path dir = Files.createTempDirectory("fl_stage_put");
        final Path file = dir.resolve("gone.txt");
        Files.writeString(file, "second, longer");
        engine.execute("PUT file://" + file.toAbsolutePath() + " @st AUTO_COMPRESS=FALSE OVERWRITE=TRUE");
        Files.delete(file);
        Files.delete(dir);
        assertAnswer("second, longer", "SELECT rf()");
        engine.execute("REMOVE @st/gone.txt");
        assertAnswer("REFUSED Remote file 'gone.txt' was not found. If you are running a copy command, please make "
                + "sure files are not deleted when they are being loaded or files are not being loaded into two "
                + "different tables concurrently with auto purge option.",
            "SELECT rf()");
    }

    @Test
    public void aProcedureReadsItsImports() {
        engine.execute("CREATE OR REPLACE PROCEDURE rp() RETURNS VARCHAR" + RUNTIME
            + "PACKAGES = ('snowflake-snowpark-python') IMPORTS = ('@st/a.txt') HANDLER = 'run' AS $$\n"
            + "import os, sys\n"
            + "def run(session):\n"
            + "    return open(os.path.join(sys._xoptions['snowflake_import_directory'], 'a.txt')).read()\n$$");
        assertAnswer("hello-top", "CALL rp()");
    }
}
