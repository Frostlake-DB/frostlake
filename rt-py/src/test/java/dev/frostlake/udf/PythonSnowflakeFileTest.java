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

/**
 * Snowpark's {@code SnowflakeFile} and {@code session.file} read a staged file at call time (live-verified): a scoped
 * URL is read, a stage path or a stage file URL only with {@code require_scoped_url=False} (in a function as in a
 * procedure), {@code rb} answers bytes, and a missing file raises a SystemError whose cause is the RuntimeError the
 * account names it with.
 */
public class PythonSnowflakeFileTest extends MeasuredCellsTestSupport {

    private static final String RUNTIME = " LANGUAGE PYTHON RUNTIME_VERSION = '3.11' ";

    @BeforeEach
    public void stage() {
        engine.execute("CREATE OR REPLACE STAGE st");
        stageLocalFile("st", "a.txt", "hello-top");
        stageLocalFile("st/dir", "f.txt", "hello-dir");
        engine.execute("CREATE OR REPLACE FUNCTION read_file(loc VARCHAR, scoped BOOLEAN, mode VARCHAR) RETURNS VARCHAR"
            + RUNTIME + "HANDLER = 'h' AS $$\n"
            + "from snowflake.snowpark.files import SnowflakeFile\n"
            + "def h(loc, scoped, mode):\n"
            + "    try:\n"
            + "        with SnowflakeFile.open(loc, mode, require_scoped_url=scoped) as f:\n"
            + "            data = f.read()\n"
            + "        return type(data).__name__ + ':' + (data if isinstance(data, str) else data.decode())\n"
            + "    except BaseException as e:\n"
            + "        cause = e.__cause__\n"
            + "        return type(e).__name__ + ':' + str(e) + ('' if cause is None else '|' + type(cause).__name__\n"
            + "            + ':' + str(cause))\n$$");
    }

    @Test
    public void aStagePathNeedsRequireScopedUrlFalse() {
        assertAnswer("RuntimeError:Url should be a scoped URL. If you are expecting an owner file here indicate so in "
            + "the SDK. for file '@st/a.txt'", "SELECT read_file('@st/a.txt', TRUE, 'r')");
        assertAnswer("str:hello-top", "SELECT read_file('@st/a.txt', FALSE, 'r')");
        assertAnswer("str:hello-dir", "SELECT read_file('@st/dir/f.txt', FALSE, 'r')");
        assertAnswer("bytes:hello-top", "SELECT read_file('@st/a.txt', FALSE, 'rb')");
    }

    @Test
    public void aScopedUrlIsReadAndAStageFileUrlOnlyWithoutTheRequirement() {
        assertAnswer("str:hello-top", "SELECT read_file(BUILD_SCOPED_FILE_URL(@st, 'a.txt'), TRUE, 'r')");
        assertAnswer("str:hello-top", "SELECT read_file(BUILD_STAGE_FILE_URL(@st, 'a.txt'), FALSE, 'r')");
        assertAnswer("RuntimeError", "SELECT SPLIT_PART(read_file(BUILD_STAGE_FILE_URL(@st, 'a.txt'), TRUE, 'r'), "
            + "':', 1)");
    }

    @Test
    public void aMissingFileRaisesASystemErrorCausedByTheRuntimeError() {
        assertAnswer("SystemError:<built-in function open_stream> returned a result with an exception set"
                + "|RuntimeError:File does not exist or not authorized for file '@st/nope.txt'",
            "SELECT read_file('@st/nope.txt', FALSE, 'r')");
    }

    @Test
    public void aProcedureReadsThroughSnowflakeFileAndSessionFile() {
        engine.execute("CREATE OR REPLACE PROCEDURE read_proc() RETURNS VARCHAR" + RUNTIME
            + "PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$\n"
            + "from snowflake.snowpark.files import SnowflakeFile\n"
            + "def run(session):\n"
            + "    a = SnowflakeFile.open('@st/a.txt', require_scoped_url=False).read()\n"
            + "    b = session.file.get_stream('@st/dir/f.txt').read().decode()\n"
            + "    return a + '|' + b\n$$");
        assertAnswer("hello-top|hello-dir", "CALL read_proc()");
    }
}
